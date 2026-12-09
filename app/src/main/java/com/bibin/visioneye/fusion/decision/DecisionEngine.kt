package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.HorizontalPosition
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
 * Result of an analysis cycle processed by the [DecisionEngine].
 *
 * @property selectedAlerts Prioritized, unsuppressed alert candidates (at most [DecisionConfig.maxSelectedAlerts]).
 * @property suppressedCount Number of detections filtered out by transient stabilization, cooldown, or capacity limit.
 * @property totalCandidateCount Total number of detections evaluated above confidence threshold.
 * @property timestampMs Epoch timestamp of the decision cycle.
 */
data class DecisionResult(
    val selectedAlerts: List<AlertCandidate> = emptyList(),
    val newAlertEvent: AlertCandidate? = null,
    val newAlertEvents: List<AlertCandidate> = emptyList(),
    val suppressedCount: Int = 0,
    val totalCandidateCount: Int = 0,
    val timestampMs: Long = System.currentTimeMillis()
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
        timestampMs = timestampMs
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
        timestampMs = timestampMs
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
    var smoothedHeight: Float = lastBoundingBox.height,
    var currentProximity: ProximityLevel = ProximityLevel.FAR,
    var candidateProximity: ProximityLevel = ProximityLevel.FAR,
    var candidateProximityObservationCount: Int = 1,
    var lastSpokenProximity: ProximityLevel? = null,
    var firstSeenElapsedMs: Long = firstSeenTimestampMs,
    var lastSeenElapsedMs: Long = lastSeenTimestampMs,
    var lastAlertElapsedMs: Long = 0L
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
     * Evaluates detections using separate wall-clock [timestampMs] for reporting and
     * monotonic [elapsedNowMs] for disappearance, persistence, and cooldown intervals.
     */
    fun process(
        detections: List<Detection>,
        timestampMs: Long,
        elapsedNowMs: Long
    ): DecisionResult = process(detections, timestampMs)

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
    private val lastAlertElapsedTimestamps = mutableMapOf<String, Long>()
    private val trackedObjects = mutableListOf<TrackedObject>()
    private val lastSpokenPositions = mutableMapOf<String, HorizontalPosition>()
    private var nextTrackId = 1
    private val lock = Any()

    override fun process(
        detections: List<Detection>,
        timestampMs: Long
    ): DecisionResult = process(detections = detections, timestampMs = timestampMs, elapsedNowMs = timestampMs)

    override fun process(
        detections: List<Detection>,
        timestampMs: Long,
        elapsedNowMs: Long
    ): DecisionResult = synchronized(lock) {
        // 1. Purge stale tracked objects using monotonic interval time and stable track IDs
        val disappearedTracks = trackedObjects.filter {
            (elapsedNowMs - it.lastSeenElapsedMs) > config.objectDisappearanceTimeoutMs
        }
        val disappearedIds = disappearedTracks.map { it.trackId }.toSet()
        for (stale in disappearedTracks) {
            lastSpokenPositions.remove(stale.className.lowercase())
        }
        if (disappearedIds.isNotEmpty()) {
            trackedObjects.removeAll { it.trackId in disappearedIds }
        }

        if (detections.isEmpty()) {
            return DecisionResult(
                selectedAlerts = emptyList(),
                newAlertEvent = null,
                suppressedCount = 0,
                totalCandidateCount = 0,
                timestampMs = timestampMs
            )
        }

        val activeCooldown = cooldownPeriodMs

        // 2. Centralized confidence filtering
        val validDetections = detections.filter { it.confidence >= config.alertConfidenceThreshold }

        // 3. Lightweight temporal tracking & association (indexed by stable Int track IDs)
        val updatedTrackIds = mutableSetOf<Int>()
        val matchedDetectionIndices = mutableSetOf<Int>()

        for (track in trackedObjects) {
            var bestMatchIndex = -1
            var bestMatchDist = Float.MAX_VALUE

            for ((index, det) in validDetections.withIndex()) {
                if (matchedDetectionIndices.contains(index)) continue
                if (!track.className.equals(det.className, ignoreCase = true)) continue

                val dx = det.boundingBox.centerX - track.lastBoundingBox.centerX
                val dy = det.boundingBox.centerY - track.lastBoundingBox.centerY
                val dist = sqrt(dx * dx + dy * dy)

                if (dist <= config.trackingMaxDisplacement && dist < bestMatchDist) {
                    bestMatchDist = dist
                    bestMatchIndex = index
                }
            }

            if (bestMatchIndex != -1) {
                val matchedDet = validDetections[bestMatchIndex]
                matchedDetectionIndices.add(bestMatchIndex)
                if (matchedDet.position == track.lastPosition) {
                    track.positionObservationCount++
                } else {
                    track.lastPosition = matchedDet.position
                    track.positionObservationCount = 1
                }
                track.lastBoundingBox = matchedDet.boundingBox
                track.confidence = matchedDet.confidence
                track.lastSeenTimestampMs = timestampMs
                track.lastSeenElapsedMs = elapsedNowMs
                track.observationCount++

                // Exponential Moving Average (EMA) smoothing for normalized height
                val rawHeight = matchedDet.boundingBox.height
                val alpha = config.proximitySmoothingAlpha
                track.smoothedHeight = alpha * rawHeight + (1f - alpha) * track.smoothedHeight

                // Target proximity calculation with dual-threshold hysteresis
                val thresholds = config.getProximityThresholds(track.className)
                val targetProximity = ProximityEstimator.resolveWithHysteresis(
                    smoothedHeight = track.smoothedHeight,
                    currentProximity = track.currentProximity,
                    thresholds = thresholds,
                    hysteresis = config.proximityHysteresisMargin
                )

                // Temporal state persistence: require 2 consecutive observations to transition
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

                updatedTrackIds.add(track.trackId)
            }
        }

        // Detections without an existing track become newly observed tracks
        for ((index, det) in validDetections.withIndex()) {
            if (!matchedDetectionIndices.contains(index)) {
                val rawHeight = det.boundingBox.height
                val thresholds = config.getProximityThresholds(det.className)
                val initialProximity = ProximityEstimator.estimate(det, thresholds)

                val newTrack = TrackedObject(
                    trackId = nextTrackId++,
                    className = det.className,
                    lastBoundingBox = det.boundingBox,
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
                    firstSeenElapsedMs = elapsedNowMs,
                    lastSeenElapsedMs = elapsedNowMs
                )
                trackedObjects.add(newTrack)
                updatedTrackIds.add(newTrack.trackId)
            }
        }

        // 4. Form candidate alerts from tracks updated in this cycle
        val candidates = mutableListOf<AlertCandidate>()
        var transientSuppressed = 0

        for (track in trackedObjects) {
            if (track.trackId !in updatedTrackIds) continue
            // Enforce temporal stability requirement for track persistence and position sector
            if (track.observationCount < config.minimumStableObservations ||
                track.positionObservationCount < config.minimumStableObservations) {
                transientSuppressed++
                continue
            }

            val priority = config.getPriorityForClass(track.className)
            val priorityRank = config.getPriorityRank(track.className)
            val message = AlertMessageFormatter.format(track.className, track.lastPosition, track.currentProximity)

            val candidate = AlertCandidate(
                className = track.className,
                confidence = track.confidence,
                position = track.lastPosition,
                priority = priority,
                priorityRank = priorityRank,
                message = message,
                timestampMs = timestampMs,
                alertType = NavigationAlertType.fromPosition(track.lastPosition),
                reason = "Stable observation (${track.observationCount} frames) in ${track.lastPosition.name} (${track.currentProximity.name})",
                observationCount = track.observationCount,
                trackId = track.trackId,
                proximity = track.currentProximity
            )
            candidates.add(candidate)
        }

        // 5. Deterministic multi-object selection ordering:
        // Priority rank descending -> Position relevance (CENTER ahead of LEFT/RIGHT) -> Confidence descending -> Persistence descending -> Position ordinal -> Class name
        val sortedCandidates = candidates.sortedWith(
            Comparator { a, b ->
                val priorityDiff = b.priorityRank.compareTo(a.priorityRank)
                if (priorityDiff != 0) return@Comparator priorityDiff

                // Position relevance: CENTER (direct path) prioritized ahead of side sectors
                val aCenter = if (a.position == HorizontalPosition.CENTER) 1 else 0
                val bCenter = if (b.position == HorizontalPosition.CENTER) 1 else 0
                val centerDiff = bCenter.compareTo(aCenter)
                if (centerDiff != 0) return@Comparator centerDiff

                val confDiff = b.confidence.compareTo(a.confidence)
                if (confDiff != 0) return@Comparator confDiff

                val obsDiff = b.observationCount.compareTo(a.observationCount)
                if (obsDiff != 0) return@Comparator obsDiff

                val posDiff = a.position.ordinal.compareTo(b.position.ordinal)
                if (posDiff != 0) return@Comparator posDiff

                a.className.compareTo(b.className)
            }
        )

        // 6. Temporal cooldown suppression and maxSelectedAlerts cap
        val selected = mutableListOf<AlertCandidate>()
        var cooldownOrCapacitySuppressed = 0
        val seenInCurrentCycle = mutableSetOf<String>()

        for (candidate in sortedCandidates) {
            val key = candidate.deduplicationKey
            val lastEmittedElapsed = lastAlertElapsedTimestamps[key]
            val isWithinCooldown = lastEmittedElapsed != null && (elapsedNowMs - lastEmittedElapsed) < activeCooldown
            val isDuplicateInSameCycle = seenInCurrentCycle.contains(key)

            if (isWithinCooldown || isDuplicateInSameCycle) {
                cooldownOrCapacitySuppressed++
                continue
            }

            if (selected.size < config.maxSelectedAlerts) {
                selected.add(candidate)
                seenInCurrentCycle.add(key)
                lastAlertTimestamps[key] = timestampMs
                lastAlertElapsedTimestamps[key] = elapsedNowMs

                // Record alert emission on tracked object
                val track = trackedObjects.find { it.trackId == candidate.trackId }
                    ?: trackedObjects.find {
                        it.className.equals(candidate.className, ignoreCase = true) && it.lastPosition == candidate.position
                    }
                track?.let {
                    it.lastAlertTimestampMs = timestampMs
                    it.lastAlertElapsedMs = elapsedNowMs
                    it.lastAlertPosition = candidate.position
                }
            } else {
                cooldownOrCapacitySuppressed++
            }
        }

        // 7. Authoritative Speech Trigger: Determine NEW eligible alert events
        // Only unsuppressed selected alerts that transition into a new speech state can trigger speech.
        // Escalation rule: Transitioning to NEAR triggers a new speech alert even in the same position.
        // De-escalation (NEAR -> MEDIUM/FAR) remains silent.
        // Stable NEAR does not repeatedly alert.
        val newAlerts = mutableListOf<AlertCandidate>()
        for (candidate in selected) {
            val track = trackedObjects.find { it.trackId == candidate.trackId }
                ?: trackedObjects.find {
                    it.className.equals(candidate.className, ignoreCase = true) && it.lastPosition == candidate.position
                }

            val alreadySpokenInThisPosition = if (track != null) {
                track.lastSpokenPosition == candidate.position
            } else {
                lastSpokenPositions[candidate.className.lowercase()] == candidate.position
            }

            val isPositionChange = !alreadySpokenInThisPosition

            // Escalation rule: Transitioning to closer proximity triggers a new speech alert
            // - FAR -> MEDIUM: updated alert
            // - MEDIUM -> NEAR (or FAR -> NEAR): urgent alert
            // - Downgrades (NEAR -> MEDIUM, NEAR -> FAR, MEDIUM -> FAR): remain silent
            val isEscalation = when {
                candidate.proximity == ProximityLevel.NEAR && track?.lastSpokenProximity != ProximityLevel.NEAR -> true
                candidate.proximity == ProximityLevel.MEDIUM && track?.lastSpokenProximity == ProximityLevel.FAR -> true
                else -> false
            }

            if (isPositionChange || isEscalation) {
                newAlerts.add(candidate)
                track?.lastSpokenPosition = candidate.position
                track?.lastSpokenProximity = candidate.proximity
                lastSpokenPositions[candidate.className.lowercase()] = candidate.position
            } else {
                // If in same position and not escalating, track state without re-alerting
                track?.lastSpokenProximity = candidate.proximity
            }
        }

        DecisionResult(
            selectedAlerts = selected,
            newAlertEvent = newAlerts.firstOrNull(),
            newAlertEvents = newAlerts,
            suppressedCount = transientSuppressed + cooldownOrCapacitySuppressed,
            totalCandidateCount = validDetections.size,
            timestampMs = timestampMs
        )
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

    override fun resetCooldowns() = synchronized(lock) {
        lastAlertTimestamps.clear()
        lastAlertElapsedTimestamps.clear()
        trackedObjects.clear()
        lastSpokenPositions.clear()
        nextTrackId = 1
    }
}
