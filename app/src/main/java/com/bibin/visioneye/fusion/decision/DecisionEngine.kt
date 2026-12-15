package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.HorizontalPosition
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Discrete alert candidate dispatched to the Decision Engine (legacy format).
 *
 * @param key Unique semantic identifier for cooldown suppression.
 * @param spokenText Short, concise speech utterance to be vocalized to the user.
 * @param priority Relative urgency rank used to arbitrate speech queueing.
 * @param timestampMs Creation epoch timestamp in milliseconds.
 */
data class AlertItem(
    val key: String,
    val spokenText: String,
    val priority: AlertPriority,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Lifecycle stage of a tracked object in [DefaultDecisionEngine].
 */
enum class TrackLifecycleState {
    /** Newly observed track awaiting [DecisionConfig.minimumStableObservations]. */
    TENTATIVE,
    /** Persistently associated track confirmed in the current cycle. */
    CONFIRMED,
    /** Previously seen track not matched in the current cycle but within expiration timeout. */
    TEMPORARILY_MISSING,
    /** Track purged after exceeding [DecisionConfig.objectDisappearanceTimeoutMs]. */
    EXPIRED
}

/**
 * Compact observed diagnostics for OD-3A object tracking and temporal stability.
 */
data class CandidateDiagnosticSnapshot(
    val trackId: Int? = null,
    val canonicalClassName: String,
    val semanticCategory: ObstacleSemanticCategory,
    val proximity: ProximityLevel,
    val centerOverlapPercent: Int,
    val stabilizedDirection: HorizontalPosition,
    val uncertainty: SpatialUncertainty,
    val priority: AlertPriority,
    val relevanceState: CandidateRelevanceState,
    val rankingPosition: Int = 0,
    val reason: String = ""
)

/**
 * Compact observed diagnostics for OD-3A/3B/3C object tracking, spatial awareness, and relevance ranking.
 */
data class TrackingDiagnostics(
    val rawDetectionCount: Int = 0,
    val activeTrackCount: Int = 0,
    val tentativeTrackCount: Int = 0,
    val confirmedTrackCount: Int = 0,
    val missingTrackCount: Int = 0,
    val expiredTrackCount: Int = 0,
    val activeTrackIds: List<Int> = emptyList(),
    val maxTrackAgeMs: Long = 0L,
    val maxLastObservationAgeMs: Long = 0L,
    val associationDurationMs: Long = 0L,
    val associationDurationUs: Long = 0L,
    val relevanceRankingDurationUs: Long = 0L,
    val lastResetReason: String? = null,
    val leftZoneBoundary: Float = 0.33f,
    val rightZoneBoundary: Float = 0.67f,
    val spatialAssessments: List<SpatialAssessment> = emptyList(),
    val rankedCandidateCount: Int = 0,
    val relevantObstacleCount: Int = 0,
    val speechEligibleCount: Int = 0,
    val selectedAlertCount: Int = 0,
    val suppressedCandidateCount: Int = 0,
    val candidateDiagnostics: List<CandidateDiagnosticSnapshot> = emptyList()
)

/**
 * Metadata for a tracked object that expired after exceeding [DecisionConfig.objectDisappearanceTimeoutMs].
 */
data class DisappearedObject(
    val trackId: Int,
    val className: String,
    val lastPosition: HorizontalPosition,
    val lastProximity: ProximityLevel
)

/**
 * Result of an analysis cycle processed by the [DecisionEngine].
 *
 * Separates:
 * - [trackedDetections]: Current-frame detections annotated with persistent `trackId` and `smoothedBoundingBox`.
 * - [relevantObstacles]: All stabilized, non-expired obstacle candidates in priority order (independent of speech cooldown).
 * - [selectedAlerts]: Cooldown-gated, capacity-capped alert candidates eligible for speech scheduling.
 * - [newAlertEvents] / [newAlertEvent]: Newly eligible speech transitions to vocalize now.
 * - [suppressedCount]: Count of transient, cooldown, or capacity-suppressed candidates.
 * - [disappearedObjects]: Tracks purged in this cycle after exceeding disappearance timeout.
 * - [trackingDiagnostics]: Real-time observed track lifecycle and timing metrics.
 */
data class DecisionResult(
    val selectedAlerts: List<AlertCandidate> = emptyList(),
    val newAlertEvent: AlertCandidate? = null,
    val newAlertEvents: List<AlertCandidate> = emptyList(),
    val suppressedCount: Int = 0,
    val totalCandidateCount: Int = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val relevantObstacles: List<AlertCandidate> = emptyList(),
    val disappearedObjects: List<DisappearedObject> = emptyList(),
    val trackedDetections: List<Detection> = emptyList(),
    val trackingDiagnostics: TrackingDiagnostics = TrackingDiagnostics()
) {
    // Secondary constructor for backward compatibility with 4-arg positional calls
    constructor(
        selectedAlerts: List<AlertCandidate>,
        suppressedCount: Int,
        totalCandidateCount: Int,
        timestampMs: Long
    ) : this(
        selectedAlerts = selectedAlerts,
        newAlertEvent = null,
        newAlertEvents = emptyList(),
        suppressedCount = suppressedCount,
        totalCandidateCount = totalCandidateCount,
        timestampMs = timestampMs,
        relevantObstacles = emptyList(),
        disappearedObjects = emptyList(),
        trackedDetections = emptyList(),
        trackingDiagnostics = TrackingDiagnostics()
    )

    // Secondary constructor for backward compatibility with 5-arg positional calls (Milestone 5B)
    constructor(
        selectedAlerts: List<AlertCandidate>,
        newAlertEvent: AlertCandidate?,
        suppressedCount: Int,
        totalCandidateCount: Int,
        timestampMs: Long
    ) : this(
        selectedAlerts = selectedAlerts,
        newAlertEvent = newAlertEvent,
        newAlertEvents = if (newAlertEvent != null) listOf(newAlertEvent) else emptyList(),
        suppressedCount = suppressedCount,
        totalCandidateCount = totalCandidateCount,
        timestampMs = timestampMs,
        relevantObstacles = emptyList(),
        disappearedObjects = emptyList(),
        trackedDetections = emptyList(),
        trackingDiagnostics = TrackingDiagnostics()
    )
}

/**
 * Lightweight spatial-temporal tracking entry representing an object observed across frames.
 */
data class TrackedObject(
    val trackId: Int,
    val className: String,
    var lastBoundingBox: BoundingBox,
    var lastPosition: HorizontalPosition,
    var observationCount: Int = 1,
    var positionObservationCount: Int = 1,
    var firstSeenTimestampMs: Long,
    var lastSeenTimestampMs: Long,
    var confidence: Float,
    var lastAlertTimestampMs: Long = 0L,
    var lastAlertPosition: HorizontalPosition? = null,
    var lastSpokenPosition: HorizontalPosition? = null,
    var lastSpokenPriority: AlertPriority? = null,
    var lastSpokenCenterRelevant: Boolean = false,
    var smoothedHeight: Float = lastBoundingBox.height,
    var currentProximity: ProximityLevel = ProximityLevel.FAR,
    var candidateProximity: ProximityLevel = ProximityLevel.FAR,
    var candidateProximityObservationCount: Int = 1,
    var lastSpokenProximity: ProximityLevel? = null,
    var smoothedBoundingBox: BoundingBox = lastBoundingBox,
    var smoothedConfidence: Float = confidence,
    var lifecycleState: TrackLifecycleState = TrackLifecycleState.TENTATIVE,
    var missedFrames: Int = 0,
    var totalMissedFrames: Int = 0,
    var rawDirection: HorizontalPosition = lastPosition,
    var candidateDirection: HorizontalPosition = lastPosition,
    var candidateDirectionObservationCount: Int = 1,
    var spatialAssessment: SpatialAssessment? = null
)

/**
 * Contract for the VisionEye Context-Aware Decision Engine.
 *
 * Arbitrates raw object detections, applies rule-based class priorities,
 * enforces temporal repeat suppression cooldowns, requires observation stability,
 * and generates concise position-aware contextual alert candidates.
 */
interface DecisionEngine {
    /**
     * Active configuration governing thresholds, cooldowns, and class priorities.
     */
    val config: DecisionConfig

    /**
     * Transforms raw YOLO detections into a small set of prioritized [DecisionResult] candidates.
     *
     * @param detections List of current object detections from the vision pipeline.
     * @param timestampMs Optional evaluation epoch timestamp (defaults to current time).
     * @return [DecisionResult] containing selected candidates and suppression metrics.
     */
    fun process(
        detections: List<Detection>,
        timestampMs: Long = System.currentTimeMillis()
    ): DecisionResult

    /**
     * Legacy evaluation for discrete [AlertItem]s.
     */
    fun shouldEmitAlert(alert: AlertItem): Boolean

    /**
     * Configurable cooldown window in milliseconds.
     */
    var cooldownPeriodMs: Long

    /**
     * Clears all recorded cooldown timestamps and tracked object history.
     */
    fun resetCooldowns()

    /**
     * Clears tracking and cooldown state while recording an observable [reason].
     */
    fun resetTracking(reason: String) {
        resetCooldowns()
    }

    /**
     * Restores speech eligibility for a tracked object whose queued announcement was
     * rejected, cancelled before starting, or expired before playback.
     */
    fun onTrackAnnouncementNotSpoken(trackId: Int) {}
}

/**
 * Concrete implementation of [DecisionEngine] with deterministic arbitration,
 * lightweight temporal stabilization across frames, and thread-safe cooldown tracking.
 */
class DefaultDecisionEngine(
    override val config: DecisionConfig = DecisionConfig()
) : DecisionEngine {

    // Secondary constructor for backward compatibility with existing tests
    constructor(cooldownPeriodMs: Long, minimumStableObservations: Int = 1) : this(
        config = DecisionConfig(
            cooldownPeriodMs = cooldownPeriodMs,
            minimumStableObservations = minimumStableObservations
        )
    )

    private var _overrideCooldownPeriodMs: Long? = null

    override var cooldownPeriodMs: Long
        get() = _overrideCooldownPeriodMs ?: config.cooldownPeriodMs
        set(value) {
            _overrideCooldownPeriodMs = value
        }

    private val lastAlertTimestamps = mutableMapOf<String, Long>()
    private val trackedObjects = mutableListOf<TrackedObject>()
    private val lastSpokenPositions = mutableMapOf<String, HorizontalPosition>()
    private var nextTrackId = 1
    private var totalExpiredTracks = 0
    private var lastResetReason: String? = null
    private val lock = Any()

    private data class AssociationCandidate(
        val trackIndex: Int,
        val detectionIndex: Int,
        val cost: Float
    )

    override fun process(
        detections: List<Detection>,
        timestampMs: Long
    ): DecisionResult = synchronized(lock) {
        val assocStartNs = System.nanoTime()

        // 1. Purge stale tracked objects that exceeded disappearance timeout
        val disappearedTracks = trackedObjects.filter {
            (timestampMs - it.lastSeenTimestampMs) > config.objectDisappearanceTimeoutMs
        }
        val disappearedObjects = disappearedTracks.map {
            it.lifecycleState = TrackLifecycleState.EXPIRED
            DisappearedObject(
                trackId = it.trackId,
                className = it.className,
                lastPosition = it.lastPosition,
                lastProximity = it.currentProximity
            )
        }
        if (disappearedTracks.isNotEmpty()) {
            totalExpiredTracks += disappearedTracks.size
            trackedObjects.removeAll(disappearedTracks.toSet())
            for (stale in disappearedTracks) {
                val stillActiveSameClass = trackedObjects.any { it.className.equals(stale.className, ignoreCase = true) }
                if (!stillActiveSameClass) {
                    lastSpokenPositions.remove(stale.className.lowercase())
                }
            }
        }

        if (detections.isEmpty()) {
            // Remaining tracks within disappearance timeout enter TEMPORARILY_MISSING without emitting stale boxes/alerts
            for (track in trackedObjects) {
                track.missedFrames++
                track.totalMissedFrames++
                track.lifecycleState = TrackLifecycleState.TEMPORARILY_MISSING
                track.spatialAssessment = track.spatialAssessment?.copy(
                    uncertainty = SpatialUncertainty.HIGH,
                    lastObservationAgeMs = (timestampMs - track.lastSeenTimestampMs).coerceAtLeast(0L)
                )
            }
            val assocElapsedNs = (System.nanoTime() - assocStartNs).coerceAtLeast(0L)
            val trackingDiag = buildTrackingDiagnosticsLocked(
                rawDetectionCount = 0,
                timestampMs = timestampMs,
                associationDurationNs = assocElapsedNs
            )
            return DecisionResult(
                selectedAlerts = emptyList(),
                newAlertEvent = null,
                suppressedCount = 0,
                totalCandidateCount = 0,
                timestampMs = timestampMs,
                relevantObstacles = emptyList(),
                disappearedObjects = disappearedObjects,
                trackedDetections = emptyList(),
                trackingDiagnostics = trackingDiag
            )
        }

        val activeCooldown = cooldownPeriodMs

        // 2. Centralized confidence, finite/non-degenerate bounding-box filtering, and DecisionConfig direction classification
        val validDetections = detections.mapNotNull { det ->
            if (det.confidence < config.alertConfidenceThreshold || !det.confidence.isFinite()) {
                return@mapNotNull null
            }
            val sanitizedBox = det.boundingBox.sanitized() ?: return@mapNotNull null
            val configDirection = config.classifyDirection(sanitizedBox.centerX)
            det.copy(boundingBox = sanitizedBox, position = configDirection)
        }

        // 3. One-to-one lightweight temporal tracking & association (global cost-sorted greedy matching)
        val candidatePairs = mutableListOf<AssociationCandidate>()
        for ((trackIdx, track) in trackedObjects.withIndex()) {
            val referenceBox = track.smoothedBoundingBox
            val trackArea = referenceBox.width * referenceBox.height

            for ((detIdx, det) in validDetections.withIndex()) {
                if (!track.className.equals(det.className, ignoreCase = true)) continue

                val detBox = det.boundingBox
                val dx = detBox.centerX - referenceBox.centerX
                val dy = detBox.centerY - referenceBox.centerY
                val dist = sqrt(dx * dx + dy * dy)
                val iou = calculateIoU(referenceBox, detBox)

                val detArea = detBox.width * detBox.height
                val maxArea = max(trackArea, detArea)
                val scaleRatio = if (maxArea > 0f) min(trackArea, detArea) / maxArea else 1f

                val spatiallyCompatible = (dist <= config.trackingMaxDisplacement || iou >= config.trackingMinIoU) &&
                    scaleRatio >= config.trackingMinScaleRatio

                if (spatiallyCompatible) {
                    val normDist = (dist / config.trackingMaxDisplacement.coerceAtLeast(0.01f)).coerceAtMost(2.0f)
                    val cost = normDist * 0.6f + (1f - iou) * 0.4f
                    candidatePairs.add(AssociationCandidate(trackIdx, detIdx, cost))
                }
            }
        }

        candidatePairs.sortWith(
            compareBy<AssociationCandidate> { it.cost }
                .thenBy { trackedObjects[it.trackIndex].trackId }
                .thenBy { it.detectionIndex }
        )

        val matchedTrackIndices = mutableSetOf<Int>()
        val matchedDetectionIndices = mutableSetOf<Int>()
        val updatedTracksInThisCycle = mutableSetOf<TrackedObject>()
        val detToTrackMap = HashMap<Int, TrackedObject>(validDetections.size)

        for (pair in candidatePairs) {
            if (matchedTrackIndices.contains(pair.trackIndex) || matchedDetectionIndices.contains(pair.detectionIndex)) {
                continue
            }
            matchedTrackIndices.add(pair.trackIndex)
            matchedDetectionIndices.add(pair.detectionIndex)

            val track = trackedObjects[pair.trackIndex]
            val matchedDet = validDetections[pair.detectionIndex]
            updateMatchedTrackLocked(track, matchedDet, timestampMs)
            updatedTracksInThisCycle.add(track)
            detToTrackMap[pair.detectionIndex] = track
        }

        // Unmatched existing tracks within disappearance timeout become TEMPORARILY_MISSING
        for ((trackIdx, track) in trackedObjects.withIndex()) {
            if (!matchedTrackIndices.contains(trackIdx)) {
                track.missedFrames++
                track.totalMissedFrames++
                track.lifecycleState = TrackLifecycleState.TEMPORARILY_MISSING
                track.spatialAssessment = track.spatialAssessment?.copy(
                    uncertainty = SpatialUncertainty.HIGH,
                    lastObservationAgeMs = (timestampMs - track.lastSeenTimestampMs).coerceAtLeast(0L)
                )
            }
        }

        // Unmatched detections become new tentative tracks (bounded by maxActiveTracks)
        for ((detIdx, det) in validDetections.withIndex()) {
            if (!matchedDetectionIndices.contains(detIdx)) {
                evictTrackIfAtCapacityLocked()
                val trackId = nextTrackId++
                val box = det.boundingBox
                val rawHeight = box.height
                val thresholds = config.getProximityThresholds(det.className)
                val initialProximity = ProximityEstimator.estimate(det, thresholds)
                val initialLifecycle = if (config.minimumStableObservations <= 1) {
                    TrackLifecycleState.CONFIRMED
                } else {
                    TrackLifecycleState.TENTATIVE
                }
                val centerOverlap = ProximityEstimator.computeCenterOverlapFraction(
                    box = box,
                    leftBoundary = config.leftZoneBoundary,
                    rightBoundary = config.rightZoneBoundary
                )
                val isTruncated = ProximityEstimator.isEdgeTruncated(box, config.edgeTruncationMargin)
                val initialUncertainty = ProximityEstimator.assessUncertainty(
                    confidence = det.confidence,
                    isTruncated = isTruncated,
                    observationCount = 1,
                    minimumStableObservations = config.minimumStableObservations,
                    missedFrames = 0,
                    isZoneTransitioning = false
                )
                val initialSpatial = SpatialAssessment(
                    trackId = trackId,
                    rawDirection = det.position,
                    stabilizedDirection = det.position,
                    apparentArea = box.area,
                    centerOverlapFraction = centerOverlap,
                    bottomEdge = box.bottom,
                    proximity = initialProximity,
                    uncertainty = initialUncertainty,
                    isTruncated = isTruncated,
                    lastObservationAgeMs = 0L
                )

                val newTrack = TrackedObject(
                    trackId = trackId,
                    className = det.className,
                    lastBoundingBox = box,
                    lastPosition = det.position,
                    observationCount = 1,
                    positionObservationCount = 1,
                    firstSeenTimestampMs = timestampMs,
                    lastSeenTimestampMs = timestampMs,
                    confidence = det.confidence,
                    smoothedHeight = rawHeight,
                    currentProximity = initialProximity,
                    candidateProximity = initialProximity,
                    candidateProximityObservationCount = 1,
                    lastSpokenProximity = null,
                    smoothedBoundingBox = box,
                    smoothedConfidence = det.confidence,
                    lifecycleState = initialLifecycle,
                    missedFrames = 0,
                    totalMissedFrames = 0,
                    rawDirection = det.position,
                    candidateDirection = det.position,
                    candidateDirectionObservationCount = 1,
                    spatialAssessment = initialSpatial
                )
                trackedObjects.add(newTrack)
                updatedTracksInThisCycle.add(newTrack)
                detToTrackMap[detIdx] = newTrack
            }
        }

        val trackedDetections = validDetections.mapIndexed { index, det ->
            val track = detToTrackMap[index]
            if (track != null) {
                det.copy(
                    trackId = track.trackId,
                    smoothedBoundingBox = track.smoothedBoundingBox
                )
            } else {
                det
            }
        }
        val assocElapsedNs = (System.nanoTime() - assocStartNs).coerceAtLeast(0L)
        val rankingStartNs = System.nanoTime()

        // 4. Form candidate alerts from current-cycle active tracks with semantic & spatial gating
        val candidates = mutableListOf<AlertCandidate>()
        val gatedDiagnostics = mutableListOf<CandidateDiagnosticSnapshot>()
        var transientSuppressed = 0
        var irrelevantSuppressed = 0

        for (track in updatedTracksInThisCycle) {
            // Missing or expired tracks must never generate obstacle alerts
            if (track.lifecycleState == TrackLifecycleState.TEMPORARILY_MISSING ||
                track.lifecycleState == TrackLifecycleState.EXPIRED
            ) {
                continue
            }

            val canonicalClass = config.canonicalClassName(track.className)
            val semanticCategory = config.getSemanticCategory(track.className)
            val spatial = track.spatialAssessment
            val centerOverlap = spatial?.centerOverlapFraction ?: 0f
            val overlapPercent = spatial?.centerOverlapPercent ?: 0
            val uncertainty = spatial?.uncertainty ?: SpatialUncertainty.LOW
            val isCenterRelevant = track.lastPosition == HorizontalPosition.CENTER ||
                centerOverlap >= config.relevantCenterOverlapThreshold

            // Enforce temporal stability requirement for track persistence and position sector
            if (track.observationCount < config.minimumStableObservations ||
                track.positionObservationCount < config.minimumStableObservations
            ) {
                transientSuppressed++
                gatedDiagnostics.add(
                    CandidateDiagnosticSnapshot(
                        trackId = track.trackId,
                        canonicalClassName = canonicalClass,
                        semanticCategory = semanticCategory,
                        proximity = track.currentProximity,
                        centerOverlapPercent = overlapPercent,
                        stabilizedDirection = track.lastPosition,
                        uncertainty = uncertainty,
                        priority = config.getPriorityForClass(canonicalClass),
                        relevanceState = CandidateRelevanceState.SUPPRESSED_TRANSIENT,
                        rankingPosition = 0,
                        reason = "Awaiting stability (${track.observationCount}/${config.minimumStableObservations})"
                    )
                )
                continue
            }

            // Semantic + spatial relevance gate for low-priority general/clutter classes
            val gatingReason = evaluateGeneralObjectSuppressionReason(
                semanticCategory = semanticCategory,
                proximity = track.currentProximity,
                isCenterRelevant = isCenterRelevant,
                confidence = track.confidence
            )
            if (gatingReason != null) {
                irrelevantSuppressed++
                gatedDiagnostics.add(
                    CandidateDiagnosticSnapshot(
                        trackId = track.trackId,
                        canonicalClassName = canonicalClass,
                        semanticCategory = semanticCategory,
                        proximity = track.currentProximity,
                        centerOverlapPercent = overlapPercent,
                        stabilizedDirection = track.lastPosition,
                        uncertainty = uncertainty,
                        priority = config.getPriorityForClass(canonicalClass),
                        relevanceState = CandidateRelevanceState.SUPPRESSED_IRRELEVANT,
                        rankingPosition = 0,
                        reason = gatingReason
                    )
                )
                continue
            }

            val basePriority = config.getPriorityForClass(canonicalClass)
            val effectivePriority = escalatePriorityBySpatialContext(
                basePriority = basePriority,
                semanticCategory = semanticCategory,
                proximity = track.currentProximity,
                isCenterRelevant = isCenterRelevant
            )
            val priorityRank = config.getPriorityRank(canonicalClass) +
                if (effectivePriority.rank > basePriority.rank) {
                    (effectivePriority.rank - basePriority.rank) * 100
                } else {
                    0
                }

            val message = AlertMessageFormatter.formatWithUncertainty(
                className = track.className,
                position = track.lastPosition,
                proximity = track.currentProximity,
                uncertainty = uncertainty
            )
            val spokenMessage = AlertMessageFormatter.formatSpoken(
                className = track.className,
                position = track.lastPosition,
                proximity = track.currentProximity,
                uncertainty = uncertainty
            )

            val candidate = AlertCandidate(
                className = track.className,
                confidence = track.confidence,
                position = track.lastPosition,
                priority = effectivePriority,
                priorityRank = priorityRank,
                message = message,
                timestampMs = timestampMs,
                alertType = NavigationAlertType.fromPosition(track.lastPosition),
                reason = "Stable [${semanticCategory.displayName}] ${track.currentProximity.name} in ${track.lastPosition.name} (overlap=$overlapPercent%, uncert=${uncertainty.name})",
                observationCount = track.observationCount,
                trackId = track.trackId,
                proximity = track.currentProximity,
                spatialAssessment = spatial,
                canonicalClassName = canonicalClass,
                semanticCategory = semanticCategory,
                relevanceState = CandidateRelevanceState.ELIGIBLE,
                rankingPosition = 0,
                selectionReason = "Ranked relevant candidate",
                spokenMessage = spokenMessage,
                groupedTrackIds = listOf(track.trackId)
            )
            candidates.add(candidate)
        }

        // 5. Deterministic OD-3C ranking comparator:
        //    1) Observation validity & freshness
        //    2) Effective AlertPriority tier
        //    3) Relative ProximityLevel (NEAR > MEDIUM > FAR)
        //    4) Center-zone relevance (CENTER or >= relevantCenterOverlapThreshold) & overlap fraction
        //    5) Semantic category tier & canonical class priority rank
        //    6) Track stability (confirmed, observations, confidence, apparent area)
        //    7) Deterministic tie-break (direction, canonical class, track ID)
        val sortedCandidates = candidates.sortedWith(
            Comparator { a, b ->
                val aObsAge = a.spatialAssessment?.lastObservationAgeMs ?: 0L
                val bObsAge = b.spatialAssessment?.lastObservationAgeMs ?: 0L
                val aFresh = if (aObsAge == 0L) 1 else 0
                val bFresh = if (bObsAge == 0L) 1 else 0
                val freshDiff = bFresh.compareTo(aFresh)
                if (freshDiff != 0) return@Comparator freshDiff
                val obsAgeDiff = aObsAge.compareTo(bObsAge)
                if (obsAgeDiff != 0) return@Comparator obsAgeDiff

                val priorityDiff = b.priority.rank.compareTo(a.priority.rank)
                if (priorityDiff != 0) return@Comparator priorityDiff

                val proximityDiff = b.proximity.rank.compareTo(a.proximity.rank)
                if (proximityDiff != 0) return@Comparator proximityDiff

                val aCenterRelevant = if (
                    a.position == HorizontalPosition.CENTER ||
                    a.centerOverlapFraction >= config.relevantCenterOverlapThreshold
                ) 1 else 0
                val bCenterRelevant = if (
                    b.position == HorizontalPosition.CENTER ||
                    b.centerOverlapFraction >= config.relevantCenterOverlapThreshold
                ) 1 else 0
                val centerRelDiff = bCenterRelevant.compareTo(aCenterRelevant)
                if (centerRelDiff != 0) return@Comparator centerRelDiff

                val overlapDiff = b.centerOverlapFraction.compareTo(a.centerOverlapFraction)
                if (overlapDiff != 0) return@Comparator overlapDiff

                val semanticDiff = b.semanticCategory.tierRank.compareTo(a.semanticCategory.tierRank)
                if (semanticDiff != 0) return@Comparator semanticDiff

                val rankDiff = b.priorityRank.compareTo(a.priorityRank)
                if (rankDiff != 0) return@Comparator rankDiff

                val aConfirmed = if (a.observationCount >= config.minimumStableObservations) 1 else 0
                val bConfirmed = if (b.observationCount >= config.minimumStableObservations) 1 else 0
                val confirmedDiff = bConfirmed.compareTo(aConfirmed)
                if (confirmedDiff != 0) return@Comparator confirmedDiff

                val obsDiff = b.observationCount.compareTo(a.observationCount)
                if (obsDiff != 0) return@Comparator obsDiff

                val confDiff = b.confidence.compareTo(a.confidence)
                if (confDiff != 0) return@Comparator confDiff

                val areaDiff = b.apparentArea.compareTo(a.apparentArea)
                if (areaDiff != 0) return@Comparator areaDiff

                val posDiff = a.position.ordinal.compareTo(b.position.ordinal)
                if (posDiff != 0) return@Comparator posDiff

                val classDiff = a.canonicalClassName.compareTo(b.canonicalClassName)
                if (classDiff != 0) return@Comparator classDiff

                (a.trackId ?: Int.MAX_VALUE).compareTo(b.trackId ?: Int.MAX_VALUE)
            }
        )

        // 6. Separate visual relevance from speech cooldown & capacity limits
        val rankedRelevantObstacles = ArrayList<AlertCandidate>(sortedCandidates.size)
        val selected = mutableListOf<AlertCandidate>()
        var cooldownOrCapacitySuppressed = 0
        val seenInCurrentCycle = mutableSetOf<String>()

        sortedCandidates.forEachIndexed { index, candidate ->
            val rankPosition = index + 1
            val key = candidate.deduplicationKey
            val lastEmitted = lastAlertTimestamps[key]
            val isWithinCooldown = lastEmitted != null && (timestampMs - lastEmitted) < activeCooldown
            val isDuplicateInSameCycle = seenInCurrentCycle.contains(key)
            val matchedTrack = trackedObjects.find { it.trackId == candidate.trackId }
            val hasPriorityEscalation = matchedTrack?.lastSpokenPriority?.let {
                candidate.priority.rank > it.rank
            } ?: false

            val updatedCandidate = when {
                isDuplicateInSameCycle -> {
                    cooldownOrCapacitySuppressed++
                    candidate.copy(
                        relevanceState = CandidateRelevanceState.SUPPRESSED_COOLDOWN,
                        rankingPosition = rankPosition,
                        selectionReason = "Duplicate deduplication key in cycle ($key)"
                    )
                }
                isWithinCooldown && !hasPriorityEscalation -> {
                    cooldownOrCapacitySuppressed++
                    candidate.copy(
                        relevanceState = CandidateRelevanceState.SUPPRESSED_COOLDOWN,
                        rankingPosition = rankPosition,
                        selectionReason = "In speech cooldown (${activeCooldown}ms)"
                    )
                }
                selected.size < config.maxSelectedAlerts -> {
                    val accepted = candidate.copy(
                        relevanceState = CandidateRelevanceState.ELIGIBLE,
                        rankingPosition = rankPosition,
                        selectionReason = if (hasPriorityEscalation && isWithinCooldown) {
                            "Selected rank #$rankPosition (priority escalation bypass)"
                        } else {
                            "Selected rank #$rankPosition"
                        }
                    )
                    selected.add(accepted)
                    seenInCurrentCycle.add(key)
                    lastAlertTimestamps[key] = timestampMs

                    // Record alert emission on tracked object
                    val track = matchedTrack
                        ?: trackedObjects.find {
                            it.className.equals(accepted.className, ignoreCase = true) && it.lastPosition == accepted.position
                        }
                    track?.let {
                        it.lastAlertTimestampMs = timestampMs
                        it.lastAlertPosition = accepted.position
                    }
                    accepted
                }
                else -> {
                    cooldownOrCapacitySuppressed++
                    candidate.copy(
                        relevanceState = CandidateRelevanceState.SUPPRESSED_CAPACITY,
                        rankingPosition = rankPosition,
                        selectionReason = "Capacity capped at maxSelectedAlerts=${config.maxSelectedAlerts}"
                    )
                }
            }
            rankedRelevantObstacles.add(updatedCandidate)
        }

        // 7. Authoritative Speech Trigger: Determine NEW eligible alert events
        // Eligible when:
        // - New confirmed track (never spoken) or stabilized position change
        // - Relative proximity escalation (FAR -> MEDIUM / NEAR, MEDIUM -> NEAR)
        // - Meaningful priority escalation
        // - Off-center object entering central view corridor meaningfully
        val newAlerts = mutableListOf<AlertCandidate>()
        for (candidate in selected) {
            val track = trackedObjects.find { it.trackId == candidate.trackId }
                ?: trackedObjects.find {
                    it.className.equals(candidate.className, ignoreCase = true) && it.lastPosition == candidate.position
                }

            val previousSpokenPos = track?.lastSpokenPosition ?: lastSpokenPositions[candidate.className.lowercase()]
            val alreadySpokenInThisPosition = previousSpokenPos == candidate.position
            val isPositionChange = !alreadySpokenInThisPosition

            val isProximityEscalation = when {
                candidate.proximity == ProximityLevel.NEAR && track?.lastSpokenProximity != ProximityLevel.NEAR -> true
                candidate.proximity == ProximityLevel.MEDIUM && track?.lastSpokenProximity == ProximityLevel.FAR -> true
                else -> false
            }

            val prevSpokenPriority = track?.lastSpokenPriority
            val isPriorityEscalation = prevSpokenPriority != null && candidate.priority.rank > prevSpokenPriority.rank

            val isSubstantialCenterEntry = track != null &&
                track.lastSpokenPosition != null &&
                !track.lastSpokenCenterRelevant &&
                candidate.centerOverlapFraction >= (config.relevantCenterOverlapThreshold + 0.10f)

            if (isPositionChange || isProximityEscalation || isPriorityEscalation || isSubstantialCenterEntry) {
                val reasonTag = when {
                    track?.lastSpokenPosition == null ->
                        "Confirmed track #${candidate.trackId ?: "?"}"
                    isPriorityEscalation ->
                        "Priority escalated (${prevSpokenPriority.name} -> ${candidate.priority.name})"
                    isProximityEscalation ->
                        "Proximity escalated (${track.lastSpokenProximity?.name ?: "NONE"} -> ${candidate.proximity.name})"
                    isSubstantialCenterEntry ->
                        "Entered central zone (overlap=${candidate.spatialAssessment?.centerOverlapPercent ?: 0}%)"
                    else ->
                        "Direction changed (${previousSpokenPos?.name ?: "NONE"} -> ${candidate.position.name})"
                }
                newAlerts.add(candidate.copy(escalationReason = reasonTag))
                track?.lastSpokenPosition = candidate.position
                track?.lastSpokenProximity = candidate.proximity
                track?.lastSpokenPriority = candidate.priority
                track?.lastSpokenCenterRelevant = candidate.position == HorizontalPosition.CENTER ||
                    candidate.centerOverlapFraction >= config.relevantCenterOverlapThreshold
                lastSpokenPositions[candidate.className.lowercase()] = candidate.position
            } else {
                // Track silent state without re-alerting
                track?.lastSpokenProximity = candidate.proximity
                track?.lastSpokenPriority = candidate.priority
            }
        }

        val candidateDiagnostics = buildList {
            rankedRelevantObstacles.forEach { cand ->
                add(
                    CandidateDiagnosticSnapshot(
                        trackId = cand.trackId,
                        canonicalClassName = cand.canonicalClassName,
                        semanticCategory = cand.semanticCategory,
                        proximity = cand.proximity,
                        centerOverlapPercent = cand.spatialAssessment?.centerOverlapPercent ?: 0,
                        stabilizedDirection = cand.position,
                        uncertainty = cand.uncertainty,
                        priority = cand.priority,
                        relevanceState = cand.relevanceState,
                        rankingPosition = cand.rankingPosition,
                        reason = cand.selectionReason
                    )
                )
            }
            addAll(gatedDiagnostics)
        }
        val suppressedTotal = transientSuppressed + irrelevantSuppressed + cooldownOrCapacitySuppressed
        val rankingElapsedNs = (System.nanoTime() - rankingStartNs).coerceAtLeast(0L)

        val trackingDiag = buildTrackingDiagnosticsLocked(
            rawDetectionCount = detections.size,
            timestampMs = timestampMs,
            associationDurationNs = assocElapsedNs,
            relevanceRankingDurationNs = rankingElapsedNs,
            rankedCandidateCount = rankedRelevantObstacles.size,
            relevantObstacleCount = rankedRelevantObstacles.size,
            speechEligibleCount = newAlerts.size,
            selectedAlertCount = selected.size,
            suppressedCandidateCount = suppressedTotal,
            candidateDiagnostics = candidateDiagnostics
        )

        DecisionResult(
            selectedAlerts = selected,
            newAlertEvent = newAlerts.firstOrNull(),
            newAlertEvents = newAlerts,
            suppressedCount = suppressedTotal,
            totalCandidateCount = validDetections.size,
            timestampMs = timestampMs,
            relevantObstacles = rankedRelevantObstacles,
            disappearedObjects = disappearedObjects,
            trackedDetections = trackedDetections,
            trackingDiagnostics = trackingDiag
        )
    }

    private fun evaluateGeneralObjectSuppressionReason(
        semanticCategory: ObstacleSemanticCategory,
        proximity: ProximityLevel,
        isCenterRelevant: Boolean,
        confidence: Float
    ): String? {
        if (semanticCategory != ObstacleSemanticCategory.GENERAL_OBJECTS) return null
        if (proximity == ProximityLevel.FAR && !isCenterRelevant) {
            return "Peripheral FAR general object suppressed"
        }
        if (confidence < config.minGeneralObjectConfidence && !isCenterRelevant && proximity != ProximityLevel.NEAR) {
            return "Low-confidence off-center general object suppressed"
        }
        return null
    }

    private fun escalatePriorityBySpatialContext(
        basePriority: AlertPriority,
        semanticCategory: ObstacleSemanticCategory,
        proximity: ProximityLevel,
        isCenterRelevant: Boolean
    ): AlertPriority {
        if (config.priorityOrder !== DecisionConfig.DEFAULT_PRIORITY_ORDER) {
            return basePriority
        }
        if (proximity == ProximityLevel.NEAR && isCenterRelevant) {
            return when (semanticCategory) {
                ObstacleSemanticCategory.VEHICLES -> AlertPriority.URGENT
                ObstacleSemanticCategory.PHYSICAL_OBSTRUCTIONS,
                ObstacleSemanticCategory.ANIMALS,
                ObstacleSemanticCategory.FURNITURE_AND_FIXTURES -> {
                    if (basePriority.rank < AlertPriority.HIGH.rank) AlertPriority.HIGH else basePriority
                }
                else -> basePriority
            }
        }
        return basePriority
    }

    private fun updateMatchedTrackLocked(
        track: TrackedObject,
        matchedDet: Detection,
        timestampMs: Long
    ) {
        val rawBox = matchedDet.boundingBox
        val rawDir = config.classifyDirection(rawBox.centerX)
        track.rawDirection = rawDir

        // Direction hysteresis + persistence per track to avoid oscillation across zone boundaries
        val targetDirection = ProximityEstimator.resolveDirectionWithHysteresis(
            normalizedX = rawBox.centerX,
            currentDirection = track.lastPosition,
            leftBoundary = config.leftZoneBoundary,
            rightBoundary = config.rightZoneBoundary,
            hysteresis = config.directionHysteresisMargin
        )

        if (targetDirection == track.lastPosition) {
            track.positionObservationCount++
            track.candidateDirection = targetDirection
            track.candidateDirectionObservationCount = 1
        } else if (targetDirection == track.candidateDirection) {
            track.candidateDirectionObservationCount++
            if (track.candidateDirectionObservationCount >= config.directionPersistenceObservations) {
                track.lastPosition = targetDirection
                track.positionObservationCount = track.candidateDirectionObservationCount
                track.candidateDirectionObservationCount = 1
            }
        } else {
            track.candidateDirection = targetDirection
            track.candidateDirectionObservationCount = 1
        }

        track.lastBoundingBox = rawBox
        track.confidence = matchedDet.confidence
        track.lastSeenTimestampMs = timestampMs
        track.observationCount++
        track.missedFrames = 0
        track.lifecycleState = if (track.observationCount >= config.minimumStableObservations) {
            TrackLifecycleState.CONFIRMED
        } else {
            TrackLifecycleState.TENTATIVE
        }

        // EMA smoothing for bounding box coordinates (reduces jitter without replacing raw lastBoundingBox)
        val boxAlpha = config.boxSmoothingAlpha.coerceIn(0.05f, 1.0f)
        val prevBox = track.smoothedBoundingBox
        val updatedSmoothedBox = BoundingBox(
            left = boxAlpha * rawBox.left + (1f - boxAlpha) * prevBox.left,
            top = boxAlpha * rawBox.top + (1f - boxAlpha) * prevBox.top,
            right = boxAlpha * rawBox.right + (1f - boxAlpha) * prevBox.right,
            bottom = boxAlpha * rawBox.bottom + (1f - boxAlpha) * prevBox.bottom
        )
        track.smoothedBoundingBox = updatedSmoothedBox

        // EMA smoothing for confidence (raw confidence remains preserved in track.confidence / Detection.confidence)
        val confAlpha = config.confidenceSmoothingAlpha.coerceIn(0.05f, 1.0f)
        track.smoothedConfidence = confAlpha * matchedDet.confidence + (1f - confAlpha) * track.smoothedConfidence

        // EMA smoothing for normalized height
        val rawHeight = rawBox.height
        val proxAlpha = config.proximitySmoothingAlpha
        track.smoothedHeight = proxAlpha * rawHeight + (1f - proxAlpha) * track.smoothedHeight

        // Effective size score combining smoothed height and apparent area for wide objects
        val effectiveScore = ProximityEstimator.computeEffectiveSizeScore(
            box = updatedSmoothedBox,
            smoothedHeight = track.smoothedHeight,
            wideBoxAreaThreshold = config.wideBoxAreaThreshold
        )

        // Target proximity calculation with dual-threshold hysteresis + conservative truncation floor
        val thresholds = config.getProximityThresholds(track.className)
        val hysteresisTarget = ProximityEstimator.resolveWithHysteresis(
            smoothedHeight = effectiveScore,
            currentProximity = track.currentProximity,
            thresholds = thresholds,
            hysteresis = config.proximityHysteresisMargin
        )
        val targetProximity = ProximityEstimator.applyTruncationFloor(
            level = hysteresisTarget,
            box = rawBox,
            areaThreshold = config.wideBoxAreaThreshold,
            margin = config.edgeTruncationMargin
        )

        // Temporal state persistence: require consecutive observations to transition
        if (targetProximity == track.currentProximity) {
            track.candidateProximity = targetProximity
            track.candidateProximityObservationCount = 1
        } else {
            if (targetProximity == track.candidateProximity) {
                track.candidateProximityObservationCount++
                if (track.candidateProximityObservationCount >= config.proximityPersistenceObservations) {
                    track.currentProximity = targetProximity
                    track.candidateProximityObservationCount = 1
                }
            } else {
                track.candidateProximity = targetProximity
                track.candidateProximityObservationCount = 1
            }
        }

        val centerOverlap = ProximityEstimator.computeCenterOverlapFraction(
            box = updatedSmoothedBox,
            leftBoundary = config.leftZoneBoundary,
            rightBoundary = config.rightZoneBoundary
        )
        val isTruncated = ProximityEstimator.isEdgeTruncated(rawBox, config.edgeTruncationMargin)
        val isZoneTransitioning = (rawDir != track.lastPosition) || (targetProximity != track.currentProximity)
        val uncertainty = ProximityEstimator.assessUncertainty(
            confidence = matchedDet.confidence,
            isTruncated = isTruncated,
            observationCount = track.observationCount,
            minimumStableObservations = config.minimumStableObservations,
            missedFrames = 0,
            isZoneTransitioning = isZoneTransitioning
        )

        track.spatialAssessment = SpatialAssessment(
            trackId = track.trackId,
            rawDirection = rawDir,
            stabilizedDirection = track.lastPosition,
            apparentArea = updatedSmoothedBox.area,
            centerOverlapFraction = centerOverlap,
            bottomEdge = updatedSmoothedBox.bottom,
            proximity = track.currentProximity,
            uncertainty = uncertainty,
            isTruncated = isTruncated,
            lastObservationAgeMs = 0L
        )
    }

    private fun evictTrackIfAtCapacityLocked() {
        val cap = config.maxActiveTracks.coerceAtLeast(1)
        while (trackedObjects.size >= cap) {
            val victim = trackedObjects
                .filter { it.lifecycleState == TrackLifecycleState.TEMPORARILY_MISSING }
                .minByOrNull { it.lastSeenTimestampMs }
                ?: trackedObjects
                    .filter { it.lifecycleState == TrackLifecycleState.TENTATIVE }
                    .minByOrNull { it.lastSeenTimestampMs }
                ?: trackedObjects.minByOrNull { it.lastSeenTimestampMs }
                ?: break
            victim.lifecycleState = TrackLifecycleState.EXPIRED
            trackedObjects.remove(victim)
            totalExpiredTracks++
        }
    }

    private fun buildTrackingDiagnosticsLocked(
        rawDetectionCount: Int,
        timestampMs: Long,
        associationDurationNs: Long,
        relevanceRankingDurationNs: Long = 0L,
        rankedCandidateCount: Int = 0,
        relevantObstacleCount: Int = 0,
        speechEligibleCount: Int = 0,
        selectedAlertCount: Int = 0,
        suppressedCandidateCount: Int = 0,
        candidateDiagnostics: List<CandidateDiagnosticSnapshot> = emptyList()
    ): TrackingDiagnostics {
        var tentative = 0
        var confirmed = 0
        var missing = 0
        var maxAge = 0L
        var maxObsAge = 0L
        val ids = ArrayList<Int>(trackedObjects.size)
        val assessments = ArrayList<SpatialAssessment>(trackedObjects.size)

        for (track in trackedObjects) {
            ids.add(track.trackId)
            when (track.lifecycleState) {
                TrackLifecycleState.TENTATIVE -> tentative++
                TrackLifecycleState.CONFIRMED -> confirmed++
                TrackLifecycleState.TEMPORARILY_MISSING -> missing++
                TrackLifecycleState.EXPIRED -> Unit
            }
            val age = (timestampMs - track.firstSeenTimestampMs).coerceAtLeast(0L)
            if (age > maxAge) maxAge = age
            val obsAge = (timestampMs - track.lastSeenTimestampMs).coerceAtLeast(0L)
            if (obsAge > maxObsAge) maxObsAge = obsAge
            track.spatialAssessment?.let { assessments.add(it.copy(lastObservationAgeMs = obsAge)) }
        }

        return TrackingDiagnostics(
            rawDetectionCount = rawDetectionCount,
            activeTrackCount = trackedObjects.size,
            tentativeTrackCount = tentative,
            confirmedTrackCount = confirmed,
            missingTrackCount = missing,
            expiredTrackCount = totalExpiredTracks,
            activeTrackIds = ids,
            maxTrackAgeMs = maxAge,
            maxLastObservationAgeMs = maxObsAge,
            associationDurationMs = associationDurationNs / 1_000_000L,
            associationDurationUs = associationDurationNs / 1_000L,
            relevanceRankingDurationUs = relevanceRankingDurationNs / 1_000L,
            lastResetReason = lastResetReason,
            leftZoneBoundary = config.leftZoneBoundary,
            rightZoneBoundary = config.rightZoneBoundary,
            spatialAssessments = assessments,
            rankedCandidateCount = rankedCandidateCount,
            relevantObstacleCount = relevantObstacleCount,
            speechEligibleCount = speechEligibleCount,
            selectedAlertCount = selectedAlertCount,
            suppressedCandidateCount = suppressedCandidateCount,
            candidateDiagnostics = candidateDiagnostics
        )
    }

    private fun calculateIoU(a: BoundingBox, b: BoundingBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)

        val interWidth = max(0f, interRight - interLeft)
        val interHeight = max(0f, interBottom - interTop)
        val interArea = interWidth * interHeight

        val areaA = a.width * a.height
        val areaB = b.width * b.height
        val unionArea = areaA + areaB - interArea

        return if (unionArea > 0f) interArea / unionArea else 0f
    }

    override fun shouldEmitAlert(alert: AlertItem): Boolean = synchronized(lock) {
        val now = alert.timestampMs
        val lastEmitted = lastAlertTimestamps[alert.key]

        // Collision warnings always break through unless identical warning happened within 1 second
        if (alert.priority == AlertPriority.COLLISION_WARNING) {
            if (lastEmitted != null && (now - lastEmitted) < 1000L) {
                return false
            }
            lastAlertTimestamps[alert.key] = now
            return true
        }

        // Standard cooldown check for all other priority alerts
        if (lastEmitted != null && (now - lastEmitted) < cooldownPeriodMs) {
            return false // Suppressed by cooldown
        }

        lastAlertTimestamps[alert.key] = now
        return true
    }

    override fun resetCooldowns() = resetTracking("Session reset")

    override fun resetTracking(reason: String) = synchronized(lock) {
        lastAlertTimestamps.clear()
        trackedObjects.clear()
        lastSpokenPositions.clear()
        nextTrackId = 1
        totalExpiredTracks = 0
        lastResetReason = reason
    }

    override fun onTrackAnnouncementNotSpoken(trackId: Int) = synchronized(lock) {
        val track = trackedObjects.find { it.trackId == trackId } ?: return
        val exactCooldownKey = "${track.className}_${track.lastPosition.name}_${track.currentProximity.name}"
        lastAlertTimestamps.remove(exactCooldownKey)
        track.lastSpokenPosition = null
        track.lastSpokenProximity = null
        track.lastSpokenPriority = null
        track.lastSpokenCenterRelevant = false
        val hasOtherTrackOfClass = trackedObjects.any {
            it.trackId != trackId && it.className.equals(track.className, ignoreCase = true)
        }
        if (!hasOtherTrackOfClass) {
            lastSpokenPositions.remove(track.className.lowercase())
        }
    }
}
