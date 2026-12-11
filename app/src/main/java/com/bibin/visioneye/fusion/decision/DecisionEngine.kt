package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.HorizontalPosition
import kotlin.math.abs

/**
 * Discrete alert candidate dispatched to the Decision Engine (legacy format).
 */
data class AlertItem(
    val key: String,
    val spokenText: String,
    val priority: AlertPriority,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Summary of an expired track returned by [DecisionEngine.process] so downstream speech
 * arbitrators can clear stale track state cleanly.
 */
data class ExpiredTrackInfo(
    val trackId: Int,
    val className: String
)

/**
 * Developer diagnostics summarizing one decision evaluation cycle without polluting the user UI.
 */
data class DecisionDiagnostics(
    val rawDetectionCount: Int = 0,
    val validDetectionCount: Int = 0,
    val activeTrackCount: Int = 0,
    val relevantObstacleCount: Int = 0,
    val selectedHazardSummary: String? = null,
    val selectedProximity: ProximityLevel = ProximityLevel.UNKNOWN,
    val selectedHazardLevel: HazardLevel? = null,
    val selectedCentralOverlap: Float = 0f,
    val selectedScaleTrend: ApparentScaleTrend = ApparentScaleTrend.INSUFFICIENT_EVIDENCE,
    val expiredTrackIds: List<Int> = emptyList(),
    val suppressionReasons: List<String> = emptyList()
)

/**
 * Result of an analysis cycle processed by the [DecisionEngine].
 */
data class DecisionResult(
    val selectedAlerts: List<AlertCandidate> = emptyList(),
    val newAlertEvent: AlertCandidate? = null,
    val newAlertEvents: List<AlertCandidate> = emptyList(),
    val suppressedCount: Int = 0,
    val totalCandidateCount: Int = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val activeHazards: List<AlertCandidate> = selectedAlerts,
    val expiredTracks: List<ExpiredTrackInfo> = emptyList(),
    val diagnostics: DecisionDiagnostics = DecisionDiagnostics()
) {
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
        activeHazards = selectedAlerts
    )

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
        activeHazards = selectedAlerts
    )
}

/**
 * Spatial-temporal tracking entry representing a detected object observed across frames.
 * Tracks are always indexed by immutable [trackId] rather than mutable hash keys.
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
    var smoothedHeight: Float = lastBoundingBox.height,
    var currentProximity: ProximityLevel = ProximityLevel.FAR,
    var candidateProximity: ProximityLevel = ProximityLevel.FAR,
    var candidateProximityObservationCount: Int = 1,
    var lastSpokenProximity: ProximityLevel? = null,
    var firstSeenElapsedMs: Long = firstSeenTimestampMs,
    var lastSeenElapsedMs: Long = lastSeenTimestampMs,
    var lastAlertElapsedMs: Long = 0L,
    // --- M1.2A tracking, spatial, trend & hazard fields ---
    var missedCount: Int = 0,
    var isMatchedInCurrentFrame: Boolean = true,
    var candidatePosition: HorizontalPosition = lastPosition,
    var candidatePositionObservationCount: Int = 1,
    var smoothedArea: Float = lastBoundingBox.width * lastBoundingBox.height,
    var trendBaselineArea: Float = lastBoundingBox.width * lastBoundingBox.height,
    var trendBaselineElapsedMs: Long = firstSeenTimestampMs,
    var scaleTrend: ApparentScaleTrend = ApparentScaleTrend.INSUFFICIENT_EVIDENCE,
    var lastSpatialAssessment: SpatialAssessment = SpatialAssessor.assess(lastBoundingBox),
    var lastProximityAssessment: ProximityAssessment? = null,
    var currentHazardLevel: HazardLevel = HazardLevel.LOW,
    var candidateHazardLevel: HazardLevel = HazardLevel.LOW,
    var candidateHazardObservationCount: Int = 1,
    var lastHazardScore: Float = 0f,
    var lastSpokenHazardLevel: HazardLevel? = null,
    var lastSpokenElapsedMs: Long = 0L,
    var pendingSpokenPosition: HorizontalPosition? = null,
    var pendingSpokenProximity: ProximityLevel? = null,
    var pendingSpokenHazardLevel: HazardLevel? = null,
    var speechRetryCount: Int = 0,
    var nextSpeechRetryAfterElapsedMs: Long = 0L
)

/**
 * Contract for VisionEye's Context-Aware Obstacle Decision Engine.
 */
interface DecisionEngine {
    val config: DecisionConfig

    fun process(
        detections: List<Detection>,
        timestampMs: Long = System.currentTimeMillis()
    ): DecisionResult

    fun process(
        detections: List<Detection>,
        timestampMs: Long,
        elapsedNowMs: Long
    ): DecisionResult = process(detections, timestampMs)

    fun process(
        detections: List<Detection>,
        timestampMs: Long,
        elapsedNowMs: Long,
        perceptionContext: PerceptionContext
    ): DecisionResult = process(detections, timestampMs, elapsedNowMs)

    fun shouldEmitAlert(alert: AlertItem): Boolean

    fun onWarningSpeechDelivered(alert: AlertCandidate, elapsedNowMs: Long) {}

    fun onWarningSpeechFailed(alert: AlertCandidate, elapsedNowMs: Long, retryable: Boolean) {}

    var cooldownPeriodMs: Long

    fun resetCooldowns()

    fun onCoordinateSystemChanged() {
        resetCooldowns()
    }
}

/**
 * Concrete M1.2A [DecisionEngine] featuring:
 * - Global 1-to-1 class-aware track association combining IoU, center distance, & scale similarity
 * - Temporary missed-detection tolerance across brief frame dropouts
 * - Normalized image-space central ROI overlap & edge/partial-visibility assessment
 * - Multi-feature heuristic relative proximity ([ProximityLevel.UNKNOWN], FAR, MEDIUM, NEAR) with hysteresis
 * - Cautious apparent scale trend assessment gated by minimum duration & reliability
 * - Rule-based hazard ranking ([HazardLevel]) decoupling class names from obstacle importance
 * - Consolidated cooldown + per-track deduplication with urgent hazard escalation bypass
 */
class DefaultDecisionEngine(
    override val config: DecisionConfig = DecisionConfig()
) : DecisionEngine {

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

    private data class AssociationCandidate(
        val trackIndex: Int,
        val detectionIndex: Int,
        val trackId: Int,
        val score: Float
    )

    private val legacyAlertTimestamps = mutableMapOf<String, Long>()
    private val lastAlertElapsedTimestamps = mutableMapOf<Int, Long>()
    private val trackedObjects = mutableListOf<TrackedObject>()
    private var nextTrackId = 1
    private val lock = Any()

    fun getActiveTracks(): List<TrackedObject> = synchronized(lock) {
        trackedObjects.map { it.copy() }
    }

    override fun process(
        detections: List<Detection>,
        timestampMs: Long
    ): DecisionResult = process(
        detections = detections,
        timestampMs = timestampMs,
        elapsedNowMs = timestampMs,
        perceptionContext = PerceptionContext()
    )

    override fun process(
        detections: List<Detection>,
        timestampMs: Long,
        elapsedNowMs: Long
    ): DecisionResult = process(
        detections = detections,
        timestampMs = timestampMs,
        elapsedNowMs = elapsedNowMs,
        perceptionContext = PerceptionContext()
    )

    override fun process(
        detections: List<Detection>,
        timestampMs: Long,
        elapsedNowMs: Long,
        perceptionContext: PerceptionContext
    ): DecisionResult = synchronized(lock) {
        // 1. Purge expired tracked objects using monotonic elapsed time & stable Int track IDs
        val disappearedTracks = trackedObjects.filter {
            (elapsedNowMs - it.lastSeenElapsedMs) > config.objectDisappearanceTimeoutMs
        }
        val expiredInfo = disappearedTracks.map { ExpiredTrackInfo(it.trackId, it.className) }
        val expiredIdSet = expiredInfo.map { it.trackId }.toSet()
        if (expiredIdSet.isNotEmpty()) {
            trackedObjects.removeAll { it.trackId in expiredIdSet }
            for (expiredId in expiredIdSet) {
                lastAlertElapsedTimestamps.remove(expiredId)
            }
        }

        if (detections.isEmpty()) {
            // Keep surviving tracks alive within disappearance timeout so 1-2 missed frames tolerate flicker
            for (track in trackedObjects) {
                track.isMatchedInCurrentFrame = false
                track.missedCount++
            }
            return DecisionResult(
                selectedAlerts = emptyList(),
                newAlertEvent = null,
                newAlertEvents = emptyList(),
                suppressedCount = 0,
                totalCandidateCount = 0,
                timestampMs = timestampMs,
                activeHazards = emptyList(),
                expiredTracks = expiredInfo,
                diagnostics = DecisionDiagnostics(
                    rawDetectionCount = 0,
                    validDetectionCount = 0,
                    activeTrackCount = trackedObjects.size,
                    relevantObstacleCount = 0,
                    expiredTrackIds = expiredInfo.map { it.trackId }
                )
            )
        }

        val activeCooldown = cooldownPeriodMs

        // 2. Confidence filter
        val validDetections = detections.filter { it.confidence >= config.alertConfidenceThreshold }

        // 3. Global 1-to-1 class-aware association (IoU + center distance + scale similarity)
        val matchedTrackIndices = mutableSetOf<Int>()
        val matchedDetectionIndices = mutableSetOf<Int>()
        val updatedTrackIds = mutableSetOf<Int>()

        val associationPairs = mutableListOf<AssociationCandidate>()
        for ((tIdx, track) in trackedObjects.withIndex()) {
            val trackCanonical = DecisionConfig.normalizeClassName(track.className)
            for ((dIdx, det) in validDetections.withIndex()) {
                val detCanonical = DecisionConfig.normalizeClassName(det.className)
                if (!trackCanonical.equals(detCanonical, ignoreCase = true)) continue

                val iou = SpatialAssessor.calculateIoU(track.lastBoundingBox, det.boundingBox)
                val dist = SpatialAssessor.centerDistance(track.lastBoundingBox, det.boundingBox)
                val scaleSim = SpatialAssessor.calculateScaleSimilarity(track.lastBoundingBox, det.boundingBox)

                val matchesByIoU = iou >= config.trackingMinIoU
                val matchesByProximity = dist <= config.trackingMaxDisplacement && scaleSim >= config.trackingMinScaleRatio
                if (matchesByIoU || matchesByProximity) {
                    val pairScore = (iou * 2.0f) - dist
                    associationPairs.add(AssociationCandidate(tIdx, dIdx, track.trackId, pairScore))
                }
            }
        }

        associationPairs.sortWith(
            compareByDescending<AssociationCandidate> { it.score }
                .thenBy { it.trackId }
                .thenBy { it.detectionIndex }
        )

        for (pair in associationPairs) {
            if (pair.trackIndex in matchedTrackIndices || pair.detectionIndex in matchedDetectionIndices) {
                continue
            }
            matchedTrackIndices.add(pair.trackIndex)
            matchedDetectionIndices.add(pair.detectionIndex)

            val track = trackedObjects[pair.trackIndex]
            val det = validDetections[pair.detectionIndex]
            updateMatchedTrackLocked(track, det, timestampMs, elapsedNowMs)
            updatedTrackIds.add(track.trackId)
        }

        // Unmatched surviving tracks remain pending within disappearance tolerance
        for ((tIdx, track) in trackedObjects.withIndex()) {
            if (tIdx !in matchedTrackIndices) {
                track.isMatchedInCurrentFrame = false
                track.missedCount++
            }
        }

        // Create fresh tracks for newly seen unmatched detections
        for ((dIdx, det) in validDetections.withIndex()) {
            if (dIdx !in matchedDetectionIndices) {
                val newTrack = createNewTrackLocked(det, timestampMs, elapsedNowMs)
                trackedObjects.add(newTrack)
                updatedTrackIds.add(newTrack.trackId)
            }
        }

        // 4. Obstacle relevance, hazard assessment, and temporal stabilization
        val stabilizedCandidates = mutableListOf<AlertCandidate>()
        val suppressionReasons = mutableListOf<String>()
        var preSelectionSuppressed = 0

        for (track in trackedObjects) {
            if (track.trackId !in updatedTrackIds || !track.isMatchedInCurrentFrame) continue

            val spatial = track.lastSpatialAssessment
            val proxAssess = track.lastProximityAssessment
                ?: ProximityEstimator.assess(
                    Detection(track.className.hashCode(), track.className, track.confidence, track.lastBoundingBox, track.lastPosition),
                    config.getProximityThresholds(track.className),
                    spatial
                )

            val relevance = HazardAssessor.assessRelevance(
                className = track.className,
                confidence = track.confidence,
                spatial = spatial,
                proximity = proxAssess,
                config = config
            )
            if (!relevance.isRelevant) {
                preSelectionSuppressed++
                suppressionReasons.add("${track.className}#${track.trackId}:${relevance.exclusionReason ?: "irrelevant"}")
                continue
            }

            val rawHazard = HazardAssessor.assessHazard(
                className = track.className,
                confidence = track.confidence,
                spatial = spatial,
                proximity = track.currentProximity,
                reliability = proxAssess.reliability,
                observationCount = track.observationCount,
                scaleTrend = track.scaleTrend,
                config = config,
                perceptionContext = perceptionContext
            )

            val stabilizedHazardLevel = updateHazardHysteresisLocked(track, rawHazard)

            // Fast-track reliable urgent central hazards after 1 observation; others wait for stability
            val isUrgentFastTrack = stabilizedHazardLevel == HazardLevel.URGENT &&
                track.confidence >= config.urgentFastTrackConfidence &&
                proxAssess.reliability == ProximityReliability.HIGH &&
                spatial.centralRegionOverlap >= 0.35f

            val requiredObs = if (isUrgentFastTrack) 1 else config.minimumStableObservations
            val isStableDirection = track.positionObservationCount >= requiredObs
            if (track.observationCount < requiredObs || !isStableDirection) {
                preSelectionSuppressed++
                suppressionReasons.add("${track.className}#${track.trackId}:stabilizing(${track.observationCount}/$requiredObs)")
                continue
            }

            val priority = stabilizedHazardLevel.toAlertPriority()
            val message = AlertMessageFormatter.format(
                className = track.className,
                position = track.lastPosition,
                proximity = track.currentProximity,
                hazardLevel = stabilizedHazardLevel
            )
            val isEscalation = isTrackEscalation(track, stabilizedHazardLevel, track.currentProximity)

            stabilizedCandidates.add(
                AlertCandidate(
                    className = track.className,
                    confidence = track.confidence,
                    position = track.lastPosition,
                    priority = priority,
                    priorityRank = priority.rank,
                    message = message,
                    timestampMs = timestampMs,
                    alertType = NavigationAlertType.fromPosition(track.lastPosition),
                    reason = rawHazard.breakdown,
                    observationCount = track.observationCount,
                    trackId = track.trackId,
                    proximity = track.currentProximity,
                    hazardLevel = stabilizedHazardLevel,
                    hazardScore = rawHazard.hazardScore,
                    centralRegionOverlap = spatial.centralRegionOverlap,
                    proximityReliability = proxAssess.reliability,
                    scaleTrend = track.scaleTrend,
                    isEscalation = isEscalation
                )
            )
        }

        // 5. Deterministic context-aware ranking:
        // hazardLevel desc -> hazardScore desc -> centralRegionOverlap desc -> confidence desc
        // -> observationCount desc -> trackId asc -> position asc -> className asc
        val sortedCandidates = stabilizedCandidates.sortedWith(
            Comparator { a, b ->
                val hazardDiff = b.hazardLevel.rank.compareTo(a.hazardLevel.rank)
                if (hazardDiff != 0) return@Comparator hazardDiff

                val scoreDiff = b.hazardScore.compareTo(a.hazardScore)
                if (scoreDiff != 0) return@Comparator scoreDiff

                val roiDiff = b.centralRegionOverlap.compareTo(a.centralRegionOverlap)
                if (roiDiff != 0) return@Comparator roiDiff

                val confDiff = b.confidence.compareTo(a.confidence)
                if (confDiff != 0) return@Comparator confDiff

                val obsDiff = b.observationCount.compareTo(a.observationCount)
                if (obsDiff != 0) return@Comparator obsDiff

                val trackDiff = (a.trackId ?: Int.MAX_VALUE).compareTo(b.trackId ?: Int.MAX_VALUE)
                if (trackDiff != 0) return@Comparator trackDiff

                val posDiff = a.position.ordinal.compareTo(b.position.ordinal)
                if (posDiff != 0) return@Comparator posDiff

                a.className.compareTo(b.className)
            }
        )

        val activeHazards = sortedCandidates.take(config.maxSelectedAlerts)

        // 6. Cooldown suppression & escalation bypass + maxSelectedAlerts cap
        val selected = mutableListOf<AlertCandidate>()
        var cooldownOrCapacitySuppressed = 0

        for (candidate in sortedCandidates) {
            val trackId = candidate.trackId
            val track = trackId?.let { id -> trackedObjects.find { it.trackId == id } }
            val lastAlertElapsed = trackId?.let { lastAlertElapsedTimestamps[it] }
            val elapsedSinceLastAlert = if (lastAlertElapsed != null) elapsedNowMs - lastAlertElapsed else Long.MAX_VALUE

            val isDirectionShiftSinceAlert = track?.lastAlertPosition != null &&
                track.lastAlertPosition != candidate.position

            val bypassesNormalCooldown = candidate.isEscalation &&
                elapsedSinceLastAlert >= config.minEscalationIntervalMs

            val isWithinCooldown = lastAlertElapsed != null &&
                elapsedSinceLastAlert < activeCooldown &&
                !bypassesNormalCooldown &&
                !isDirectionShiftSinceAlert

            if (isWithinCooldown) {
                cooldownOrCapacitySuppressed++
                suppressionReasons.add("${candidate.className}#${trackId}:cooldown")
                continue
            }

            if (selected.size < config.maxSelectedAlerts) {
                selected.add(candidate)
                if (trackId != null) {
                    lastAlertElapsedTimestamps[trackId] = elapsedNowMs
                }
                track?.let {
                    it.lastAlertTimestampMs = timestampMs
                    it.lastAlertElapsedMs = elapsedNowMs
                    it.lastAlertPosition = candidate.position
                }
            } else {
                cooldownOrCapacitySuppressed++
                suppressionReasons.add("${candidate.className}#${trackId}:capacity_cap")
            }
        }

        // 7. Authoritative per-track speech trigger:
        // Speak once on initial stabilization, on stabilized direction change, or on hazard escalation.
        // Reservation prevents duplicate submission while speech is in-flight; lastSpoken* commits upon delivery.
        val newAlerts = mutableListOf<AlertCandidate>()
        for (candidate in selected) {
            val track = candidate.trackId?.let { id -> trackedObjects.find { it.trackId == id } } ?: continue

            val effectivePos = track.pendingSpokenPosition ?: track.lastSpokenPosition
            val effectiveHazard = track.pendingSpokenHazardLevel ?: track.lastSpokenHazardLevel
            val effectiveProx = track.pendingSpokenProximity ?: track.lastSpokenProximity

            val neverSpokenOrPending = effectivePos == null
            val isPositionChange = effectivePos != null && effectivePos != candidate.position
            val isEscalation = isEscalationBeyond(
                prevHazard = effectiveHazard,
                prevProx = effectiveProx,
                nextHazardLevel = candidate.hazardLevel,
                nextProximity = candidate.proximity
            )
            val stateChanged = isPositionChange || isEscalation
            val retryAllowed = elapsedNowMs >= track.nextSpeechRetryAfterElapsedMs

            if ((neverSpokenOrPending && retryAllowed) || stateChanged) {
                if (stateChanged) {
                    track.speechRetryCount = 0
                    track.nextSpeechRetryAfterElapsedMs = 0L
                }
                newAlerts.add(candidate)
                track.pendingSpokenPosition = candidate.position
                track.pendingSpokenProximity = candidate.proximity
                track.pendingSpokenHazardLevel = candidate.hazardLevel
            } else if (track.lastSpokenPosition != null && track.pendingSpokenPosition == null) {
                // Keep confirmed spoken baseline aligned cleanly across silent de-escalations
                track.lastSpokenProximity = candidate.proximity
                track.lastSpokenHazardLevel = candidate.hazardLevel
            }
        }

        val topHazard = activeHazards.firstOrNull() ?: selected.firstOrNull()
        DecisionResult(
            selectedAlerts = selected,
            newAlertEvent = newAlerts.firstOrNull(),
            newAlertEvents = newAlerts,
            suppressedCount = preSelectionSuppressed + cooldownOrCapacitySuppressed,
            totalCandidateCount = validDetections.size,
            timestampMs = timestampMs,
            activeHazards = activeHazards,
            expiredTracks = expiredInfo,
            diagnostics = DecisionDiagnostics(
                rawDetectionCount = detections.size,
                validDetectionCount = validDetections.size,
                activeTrackCount = trackedObjects.size,
                relevantObstacleCount = stabilizedCandidates.size,
                selectedHazardSummary = topHazard?.let { "${it.className} (${it.hazardLevel.name}, ${it.proximity.name}, score=${it.hazardScore.toInt()})" },
                selectedProximity = topHazard?.proximity ?: ProximityLevel.UNKNOWN,
                selectedHazardLevel = topHazard?.hazardLevel,
                selectedCentralOverlap = topHazard?.centralRegionOverlap ?: 0f,
                selectedScaleTrend = topHazard?.scaleTrend ?: ApparentScaleTrend.INSUFFICIENT_EVIDENCE,
                expiredTrackIds = expiredInfo.map { it.trackId },
                suppressionReasons = suppressionReasons.take(6)
            )
        )
    }

    private fun createNewTrackLocked(
        det: Detection,
        timestampMs: Long,
        elapsedNowMs: Long
    ): TrackedObject {
        val spatial = SpatialAssessor.assess(det.boundingBox, config.spatialRoiConfig)
        val thresholds = config.getProximityThresholds(det.className)
        val proxAssess = ProximityEstimator.assess(det, thresholds, spatial)
        val initialArea = spatial.area

        return TrackedObject(
            trackId = nextTrackId++,
            className = det.className,
            lastBoundingBox = det.boundingBox,
            lastPosition = spatial.direction,
            observationCount = 1,
            positionObservationCount = 1,
            firstSeenTimestampMs = timestampMs,
            lastSeenTimestampMs = timestampMs,
            confidence = det.confidence,
            smoothedHeight = proxAssess.compositeSignal,
            currentProximity = proxAssess.level,
            candidateProximity = proxAssess.level,
            candidateProximityObservationCount = 1,
            lastSpokenProximity = null,
            firstSeenElapsedMs = elapsedNowMs,
            lastSeenElapsedMs = elapsedNowMs,
            missedCount = 0,
            isMatchedInCurrentFrame = true,
            candidatePosition = spatial.direction,
            candidatePositionObservationCount = 1,
            smoothedArea = initialArea,
            trendBaselineArea = initialArea,
            trendBaselineElapsedMs = elapsedNowMs,
            scaleTrend = ApparentScaleTrend.INSUFFICIENT_EVIDENCE,
            lastSpatialAssessment = spatial,
            lastProximityAssessment = proxAssess
        )
    }

    private fun updateMatchedTrackLocked(
        track: TrackedObject,
        det: Detection,
        timestampMs: Long,
        elapsedNowMs: Long
    ) {
        val spatial = SpatialAssessor.assess(det.boundingBox, config.spatialRoiConfig)
        val thresholds = config.getProximityThresholds(track.className)
        val proxAssess = ProximityEstimator.assess(det, thresholds, spatial)

        // Direction hysteresis / confirmation
        if (spatial.direction == track.lastPosition) {
            track.positionObservationCount++
            track.candidatePosition = spatial.direction
            track.candidatePositionObservationCount = 1
        } else {
            if (spatial.direction == track.candidatePosition) {
                track.candidatePositionObservationCount++
                if (track.candidatePositionObservationCount >= config.directionPersistenceObservations) {
                    track.lastPosition = spatial.direction
                    track.positionObservationCount = track.candidatePositionObservationCount
                }
            } else {
                track.candidatePosition = spatial.direction
                track.candidatePositionObservationCount = 1
                // On single-frame requirement configs (e.g. unit tests with minObs = 1), switch right away
                if (config.directionPersistenceObservations <= 1 || config.minimumStableObservations <= 1) {
                    track.lastPosition = spatial.direction
                    track.positionObservationCount = 1
                }
            }
        }

        track.lastBoundingBox = det.boundingBox
        track.confidence = det.confidence
        track.lastSeenTimestampMs = timestampMs
        track.lastSeenElapsedMs = elapsedNowMs
        track.observationCount++
        track.missedCount = 0
        track.isMatchedInCurrentFrame = true
        track.lastSpatialAssessment = spatial
        track.lastProximityAssessment = proxAssess

        // Composite proximity smoothing & hysteresis
        if (proxAssess.level == ProximityLevel.UNKNOWN && proxAssess.reliability == ProximityReliability.LOW) {
            // Do not corrupt valid smoothed signal on transient extreme clip; if still uninitialized, keep UNKNOWN
            if (track.currentProximity != ProximityLevel.UNKNOWN && track.observationCount <= 2) {
                track.currentProximity = ProximityLevel.UNKNOWN
            }
        } else {
            val alpha = config.proximitySmoothingAlpha
            if (track.smoothedHeight <= 0f || track.currentProximity == ProximityLevel.UNKNOWN) {
                track.smoothedHeight = proxAssess.compositeSignal
            } else {
                track.smoothedHeight = alpha * proxAssess.compositeSignal + (1f - alpha) * track.smoothedHeight
            }
            val targetProximity = ProximityEstimator.resolveWithHysteresis(
                smoothedHeight = track.smoothedHeight,
                currentProximity = track.currentProximity,
                thresholds = thresholds,
                hysteresis = config.proximityHysteresisMargin
            )
            if (targetProximity == track.currentProximity) {
                track.candidateProximity = targetProximity
                track.candidateProximityObservationCount = 1
            } else if (track.currentProximity == ProximityLevel.UNKNOWN && targetProximity != ProximityLevel.UNKNOWN) {
                track.currentProximity = targetProximity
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
        }

        // Apparent scale trend assessment (strictly cautious: requires min observations, duration, and reliability)
        val areaAlpha = config.proximitySmoothingAlpha
        track.smoothedArea = if (track.smoothedArea <= 0f) {
            spatial.area
        } else {
            areaAlpha * spatial.area + (1f - areaAlpha) * track.smoothedArea
        }
        val elapsedSinceFirstSeen = elapsedNowMs - track.firstSeenElapsedMs
        if (track.observationCount < config.minTrendObservations ||
            elapsedSinceFirstSeen < config.minTrendDurationMs ||
            proxAssess.reliability == ProximityReliability.LOW ||
            track.trendBaselineArea <= 0.0005f
        ) {
            track.scaleTrend = ApparentScaleTrend.INSUFFICIENT_EVIDENCE
            if (track.trendBaselineArea <= 0.0005f && spatial.area > 0.0005f) {
                track.trendBaselineArea = spatial.area
                track.trendBaselineElapsedMs = elapsedNowMs
            }
        } else {
            val relDelta = (track.smoothedArea - track.trendBaselineArea) / track.trendBaselineArea.coerceAtLeast(1e-4f)
            track.scaleTrend = when {
                relDelta >= config.trendRelativeChangeThreshold -> ApparentScaleTrend.INCREASING
                relDelta <= -config.trendRelativeChangeThreshold -> ApparentScaleTrend.DECREASING
                else -> ApparentScaleTrend.STABLE
            }
            // Gently update baseline over time so stationary scenes stay calibrated
            val baseAlpha = 0.12f
            track.trendBaselineArea = baseAlpha * track.smoothedArea + (1f - baseAlpha) * track.trendBaselineArea
            track.trendBaselineElapsedMs = elapsedNowMs
        }
    }

    private fun updateHazardHysteresisLocked(
        track: TrackedObject,
        rawHazard: HazardAssessment
    ): HazardLevel {
        val target = rawHazard.hazardLevel
        val score = rawHazard.hazardScore

        if (track.observationCount <= 1) {
            track.currentHazardLevel = target
            track.candidateHazardLevel = target
            track.candidateHazardObservationCount = 1
            track.lastHazardScore = score
            return target
        }

        val current = track.currentHazardLevel
        if (target == current) {
            track.candidateHazardLevel = target
            track.candidateHazardObservationCount = 1
            track.lastHazardScore = score
            return current
        }

        // Apply score hysteresis on de-escalation to stop boundary chatter
        if (target.rank < current.rank) {
            val dropMargin = config.hazardEscalationHysteresisMargin
            val thresholdForCurrent = when (current) {
                HazardLevel.URGENT -> 76f
                HazardLevel.HIGH -> 50f
                HazardLevel.MODERATE -> 28f
                HazardLevel.LOW -> 0f
            }
            if (score >= (thresholdForCurrent - dropMargin) && abs(track.lastHazardScore - score) < 12f) {
                track.lastHazardScore = score
                return current
            }
        }

        if (target == track.candidateHazardLevel) {
            track.candidateHazardObservationCount++
            if (track.candidateHazardObservationCount >= 2 ||
                (target == HazardLevel.URGENT && track.confidence >= config.urgentFastTrackConfidence)
            ) {
                track.currentHazardLevel = target
                track.candidateHazardObservationCount = 1
            }
        } else {
            track.candidateHazardLevel = target
            track.candidateHazardObservationCount = 1
        }
        track.lastHazardScore = score
        return track.currentHazardLevel
    }

    private fun isTrackEscalation(
        track: TrackedObject,
        nextHazardLevel: HazardLevel,
        nextProximity: ProximityLevel
    ): Boolean = isEscalationBeyond(
        prevHazard = track.lastSpokenHazardLevel,
        prevProx = track.lastSpokenProximity,
        nextHazardLevel = nextHazardLevel,
        nextProximity = nextProximity
    )

    private fun isEscalationBeyond(
        prevHazard: HazardLevel?,
        prevProx: ProximityLevel?,
        nextHazardLevel: HazardLevel,
        nextProximity: ProximityLevel
    ): Boolean {
        val prev = prevHazard ?: return false
        val hazardIncreased = nextHazardLevel.rank > prev.rank
        val proxIncreased = when {
            nextProximity == ProximityLevel.NEAR && prevProx != null && prevProx != ProximityLevel.NEAR -> true
            nextProximity == ProximityLevel.MEDIUM && prevProx == ProximityLevel.FAR -> true
            else -> false
        }
        return hazardIncreased || proxIncreased
    }

    override fun onWarningSpeechDelivered(alert: AlertCandidate, elapsedNowMs: Long) {
        val id = alert.trackId ?: return
        synchronized(lock) {
            val track = trackedObjects.find { it.trackId == id } ?: return
            track.lastSpokenPosition = alert.position
            track.lastSpokenProximity = alert.proximity
            track.lastSpokenHazardLevel = alert.hazardLevel
            track.lastSpokenElapsedMs = elapsedNowMs
            if (track.pendingSpokenPosition == alert.position &&
                track.pendingSpokenProximity == alert.proximity &&
                track.pendingSpokenHazardLevel == alert.hazardLevel
            ) {
                track.pendingSpokenPosition = null
                track.pendingSpokenProximity = null
                track.pendingSpokenHazardLevel = null
            }
            track.speechRetryCount = 0
            track.nextSpeechRetryAfterElapsedMs = 0L
        }
    }

    override fun onWarningSpeechFailed(
        alert: AlertCandidate,
        elapsedNowMs: Long,
        retryable: Boolean
    ) {
        val id = alert.trackId ?: return
        synchronized(lock) {
            val track = trackedObjects.find { it.trackId == id } ?: return
            if (track.pendingSpokenPosition == alert.position &&
                track.pendingSpokenProximity == alert.proximity &&
                track.pendingSpokenHazardLevel == alert.hazardLevel
            ) {
                track.pendingSpokenPosition = null
                track.pendingSpokenProximity = null
                track.pendingSpokenHazardLevel = null
            }
            if (!retryable) {
                // Do not retry cancelled/interrupted/expired obsolete warnings unless state later escalates or shifts
                track.nextSpeechRetryAfterElapsedMs = Long.MAX_VALUE
                return
            }
            track.speechRetryCount++
            track.nextSpeechRetryAfterElapsedMs = if (track.speechRetryCount <= config.maxWarningRetries) {
                elapsedNowMs + config.warningRetryBackoffMs
            } else {
                Long.MAX_VALUE
            }
        }
    }

    override fun shouldEmitAlert(alert: AlertItem): Boolean = synchronized(lock) {
        val now = alert.timestampMs
        val lastEmitted = legacyAlertTimestamps[alert.key]

        if (alert.priority == AlertPriority.COLLISION_WARNING) {
            if (lastEmitted != null && (now - lastEmitted) < 1000L) {
                return false
            }
            legacyAlertTimestamps[alert.key] = now
            return true
        }

        if (lastEmitted != null && (now - lastEmitted) < cooldownPeriodMs) {
            return false
        }

        legacyAlertTimestamps[alert.key] = now
        return true
    }

    override fun resetCooldowns() = synchronized(lock) {
        legacyAlertTimestamps.clear()
        lastAlertElapsedTimestamps.clear()
        trackedObjects.clear()
        nextTrackId = 1
    }
}
