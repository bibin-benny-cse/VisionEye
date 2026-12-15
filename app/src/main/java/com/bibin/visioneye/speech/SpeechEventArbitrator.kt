package com.bibin.visioneye.speech

import android.util.Log
import com.bibin.visioneye.ai.HorizontalPosition
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.fusion.decision.AlertMessageFormatter
import com.bibin.visioneye.fusion.decision.AlertPriority
import com.bibin.visioneye.fusion.decision.ProximityLevel
import com.bibin.visioneye.fusion.decision.SpatialUncertainty
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

/**
 * Representation of a speech alert queued for sequential vocalization.
 */
data class QueuedSpeechAlert(
    val alert: AlertCandidate,
    val semanticKey: String,
    val enqueuedTimestampMs: Long = System.currentTimeMillis(),
    val sessionGeneration: Long = 0L,
    val trackIds: List<Int> = alert.groupedTrackIds,
    val spokenText: String = alert.spokenMessage
)

/**
 * Observable runtime diagnostic state of the [SpeechEventArbitrator].
 *
 * Separates proposed, accepted, started, completed, expired, and interrupted announcement state.
 */
data class SpeechArbitratorState(
    val isSpeaking: Boolean = false,
    val activeAlertMessage: String? = null,
    val queuedCount: Int = 0,
    val lastCompletedMessage: String? = null,
    val sessionId: String? = null,
    val sessionGeneration: Long = 0L,
    val latestProposedMessage: String? = null,
    val latestAcceptedMessage: String? = null,
    val latestStartedMessage: String? = null,
    val latestSuppressionReason: String? = null,
    val duplicateSuppressionCount: Long = 0L,
    val expiredAnnouncementCount: Long = 0L,
    val interruptedAnnouncementCount: Long = 0L,
    val lastAnnouncementAgeMs: Long? = null,
    val associatedTrackIds: List<Int> = emptyList(),
    val priorityEscalationReason: String? = null
)

/**
 * Authoritative single-channel speech arbitrator for obstacle alerts.
 *
 * Ensures only ONE obstacle message is vocalized at any time:
 * - Correlates utterance callbacks strictly with [activeUtteranceId] and active session generation.
 * - Arbitrates multiple selected alerts sequentially or as bounded concise groups.
 * - Uses track-scoped lifecycle suppression paired with short class/zone de-chatter windows.
 * - Drops stale queued alerts exceeding [pendingAlertMaxAgeMs] or belonging to expired tracks/sessions.
 * - Distinguishes queue acceptance from actual started/completed TTS callbacks.
 */
interface SpeechEventArbitrator {
    fun submit(alert: AlertCandidate): Boolean

    fun submit(alerts: List<AlertCandidate>) {
        for (alert in alerts) {
            submit(alert)
        }
    }

    /**
     * Evaluates a frame's eligible obstacle alerts with optional bounded multi-object grouping,
     * session-generation fencing, and stale queued track eviction.
     */
    fun submitObstacleBatch(
        alerts: List<AlertCandidate>,
        activeTrackIds: Set<Int> = emptySet(),
        sessionGeneration: Long? = null
    ) {
        submit(alerts)
    }

    /**
     * Binds the arbitrator to a new active camera/mode speech session and clears stale items.
     */
    fun beginSession(sessionId: String?, sessionGeneration: Long) {}

    /**
     * Removes obsolete queued alerts for tracks no longer active in the current detection cycle.
     */
    fun onFrameHeartbeat(activeTrackIds: Set<Int>) {}

    /**
     * Releases suppression state for an expired tracked object ID.
     */
    fun onTrackDisappeared(trackId: Int) {}

    /**
     * Registers a callback notified (outside internal locks) when a submitted track alert
     * is rejected, expired, or cancelled before playback starts.
     */
    fun setOnAnnouncementRejectedOrCancelledCallback(callback: ((List<Int>) -> Unit)?) {}

    val queuedCount: Int
    val isSpeaking: Boolean
    val activeAlert: AlertCandidate?
    val state: StateFlow<SpeechArbitratorState>

    fun clear(stopActiveSpeech: Boolean = true)

    /**
     * Notifies the arbitrator that a previously observed semantic alert key has disappeared
     * from the camera view so future appearances of the same class and zone are eligible again.
     */
    fun onAlertKeyDisappeared(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel
    ) {}

    /**
     * Notifies the arbitrator that all tracked instances of [className] have disappeared.
     */
    fun onObjectDisappeared(className: String) {}
}

/**
 * Production implementation of [SpeechEventArbitrator].
 *
 * Thread-safe, single-channel speech queue correlated by unique utterance IDs and session generation.
 */
class DefaultSpeechEventArbitrator(
    private val speechController: SpeechController,
    val pendingAlertMaxAgeMs: Long = 4000L,
    val activeUtteranceTimeoutMs: Long = 10000L,
    val spokenKeyRetentionMs: Long = DEFAULT_SPOKEN_KEY_RETENTION_MS,
    val classZoneCooldownMs: Long = DEFAULT_CLASS_ZONE_COOLDOWN_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : SpeechEventArbitrator, SpeechUtteranceListener {

    private val lock = Any()
    private val pendingQueue = ArrayDeque<QueuedSpeechAlert>()
    private val activeOrPendingKeys = mutableSetOf<String>()
    private val spokenSemanticTimestamps = mutableMapOf<String, Long>()
    private val spokenTrackTimestamps = mutableMapOf<Int, Long>()
    private val spokenClassZoneTimestamps = mutableMapOf<String, Long>()

    private var _activeAlert: AlertCandidate? = null
    private var _activeQueuedItem: QueuedSpeechAlert? = null
    private var activeUtteranceId: String? = null
    private var activeUtteranceStartedAtMs: Long = 0L
    private var activeUtteranceStarted: Boolean = false
    private var activeUtteranceSessionGen: Long = 0L
    private var activeSessionId: String? = null
    private var currentSessionGeneration: Long = 0L

    private var lastCompletedMessage: String? = null
    private var latestProposedMessage: String? = null
    private var latestAcceptedMessage: String? = null
    private var latestStartedMessage: String? = null
    private var latestSuppressionReason: String? = null
    private var duplicateSuppressionCount: Long = 0L
    private var expiredAnnouncementCount: Long = 0L
    private var interruptedAnnouncementCount: Long = 0L
    private var lastAnnouncementAgeMs: Long? = null
    private var lastAssociatedTrackIds: List<Int> = emptyList()
    private var latestPriorityEscalationReason: String? = null

    @Volatile
    private var rejectedOrCancelledCallback: ((List<Int>) -> Unit)? = null

    private val _state = MutableStateFlow(SpeechArbitratorState())
    override val state: StateFlow<SpeechArbitratorState> = _state.asStateFlow()

    override val queuedCount: Int
        get() = synchronized(lock) { pendingQueue.size }

    override val isSpeaking: Boolean
        get() = synchronized(lock) { _activeAlert != null }

    override val activeAlert: AlertCandidate?
        get() = synchronized(lock) { _activeAlert }

    init {
        speechController.addUtteranceListener(this)
    }

    override fun setOnAnnouncementRejectedOrCancelledCallback(callback: ((List<Int>) -> Unit)?) {
        rejectedOrCancelledCallback = callback
    }

    override fun beginSession(sessionId: String?, sessionGeneration: Long) {
        var expiredIdsToRestore: List<Int> = emptyList()
        synchronized(lock) {
            currentSessionGeneration = sessionGeneration
            activeSessionId = sessionId
            expiredIdsToRestore = clearQueueAndTrackStateLocked()
            updateStateLocked()
        }
        if (expiredIdsToRestore.isNotEmpty()) {
            notifyUnspokenTrackIds(expiredIdsToRestore)
        }
    }

    override fun onFrameHeartbeat(activeTrackIds: Set<Int>) {
        val expiredTrackIds = mutableListOf<Int>()
        synchronized(lock) {
            val now = clock()
            recoverFromMissingCallbackLocked(now)?.let { expiredTrackIds.addAll(it) }
            evictStalePendingLocked(now, activeTrackIds, expiredTrackIds)
            if (expiredTrackIds.isNotEmpty()) {
                updateStateLocked()
            }
        }
        if (expiredTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(expiredTrackIds)
        }
    }

    override fun submit(alert: AlertCandidate): Boolean {
        val unstartedTrackIds = mutableListOf<Int>()
        val accepted = synchronized(lock) {
            submitSingleLocked(alert, useSpokenMessage = false, unstartedTrackIds = unstartedTrackIds)
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
        return accepted
    }

    override fun submitObstacleBatch(
        alerts: List<AlertCandidate>,
        activeTrackIds: Set<Int>,
        sessionGeneration: Long?
    ) {
        val unstartedTrackIds = mutableListOf<Int>()
        synchronized(lock) {
            val now = clock()
            recoverFromMissingCallbackLocked(now)?.let { unstartedTrackIds.addAll(it) }
            purgeExpiredSpokenKeysLocked(now)

            if (sessionGeneration != null && sessionGeneration != currentSessionGeneration) {
                latestSuppressionReason = "Stale camera session ($sessionGeneration != $currentSessionGeneration)"
                updateStateLocked()
                return@synchronized
            }

            if (activeTrackIds.isNotEmpty()) {
                evictStalePendingLocked(now, activeTrackIds, unstartedTrackIds)
            }

            if (alerts.isEmpty()) return@synchronized

            val eligible = alerts.filter { cand ->
                val blockReason = evaluateDuplicateBlockReasonLocked(cand, now)
                if (blockReason != null) {
                    duplicateSuppressionCount++
                    latestSuppressionReason = blockReason
                    false
                } else {
                    true
                }
            }
            if (eligible.isEmpty()) {
                updateStateLocked()
                return@synchronized
            }

            val composed = composeGroupedAlertLocked(eligible)
            submitSingleLocked(composed, useSpokenMessage = true, unstartedTrackIds = unstartedTrackIds)
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
    }

    private fun composeGroupedAlertLocked(eligible: List<AlertCandidate>): AlertCandidate {
        if (eligible.size == 1) {
            val single = eligible.first()
            return single.copy(
                spokenMessage = single.spokenMessage.ifBlank {
                    AlertMessageFormatter.formatSpoken(
                        className = single.className,
                        position = single.position,
                        proximity = single.proximity,
                        uncertainty = single.uncertainty
                    )
                }
            )
        }

        // Group same-class distinct confirmed tracks sharing zone & proximity (e.g. "Two people ahead.")
        val groupedByClassZoneProx = linkedMapOf<String, MutableList<AlertCandidate>>()
        val remainingSingles = mutableListOf<AlertCandidate>()
        for (cand in eligible) {
            val tid = cand.trackId
            if (tid != null) {
                val gKey = "${cand.canonicalClassName}|${cand.position.name}|${cand.proximity.name}"
                groupedByClassZoneProx.getOrPut(gKey) { mutableListOf() }.add(cand)
            } else {
                remainingSingles.add(cand)
            }
        }

        val collapsed = mutableListOf<AlertCandidate>()
        for ((_, group) in groupedByClassZoneProx) {
            val distinctTracks = group.distinctBy { it.trackId }
            if (distinctTracks.size >= 2) {
                val limited = distinctTracks.take(MAX_SAME_CLASS_GROUP)
                val primary = limited.maxWithOrNull(
                    compareBy<AlertCandidate> { it.priority.rank }.thenBy { it.proximity.rank }
                ) ?: limited.first()
                val highestUncertainty = if (limited.any { it.uncertainty == SpatialUncertainty.HIGH }) {
                    SpatialUncertainty.HIGH
                } else {
                    primary.uncertainty
                }
                val groupedPhrase = AlertMessageFormatter.formatGroupedSameClass(
                    className = primary.className,
                    count = limited.size,
                    position = primary.position,
                    proximity = primary.proximity,
                    uncertainty = highestUncertainty
                )
                collapsed.add(
                    primary.copy(
                        spokenMessage = groupedPhrase,
                        groupedTrackIds = limited.mapNotNull { it.trackId },
                        escalationReason = limited.firstNotNullOfOrNull { it.escalationReason }
                    )
                )
            } else {
                collapsed.addAll(distinctTracks)
            }
        }
        collapsed.addAll(remainingSingles)

        // Cap spoken phrases to 2 short clauses per cycle to avoid cognitive overload
        val chosen = collapsed.take(MAX_GROUPED_CLAUSES)
        if (chosen.size == 1) {
            return chosen.first()
        }

        val lead = chosen.maxByOrNull { it.priority.rank } ?: chosen.first()
        val combinedText = AlertMessageFormatter.formatMultiClause(
            chosen.map { it.spokenMessage }
        )
        val combinedTracks = chosen.flatMap { it.groupedTrackIds }.distinct()
        val escalation = chosen.firstNotNullOfOrNull { it.escalationReason }

        return lead.copy(
            spokenMessage = combinedText,
            groupedTrackIds = combinedTracks,
            escalationReason = escalation
        )
    }

    private fun evaluateDuplicateBlockReasonLocked(alert: AlertCandidate, now: Long): String? {
        val key = getSemanticKey(alert)
        if (activeOrPendingKeys.contains(key)) {
            return "Active or pending duplicate ($key)"
        }
        if (alert.trackId != null) {
            val ids = alert.groupedTrackIds.ifEmpty { listOf(alert.trackId) }
            val hasEscalation = alert.escalationReason != null &&
                !alert.escalationReason.startsWith("Confirmed track")
            if (!hasEscalation && spokenSemanticTimestamps.containsKey(key)) {
                return "Already announced track key ($key)"
            }
            if (!hasEscalation && alert.priority < AlertPriority.HIGH) {
                val czKey = getClassZoneKey(alert)
                val lastCz = spokenClassZoneTimestamps[czKey]
                if (lastCz != null && (now - lastCz) < classZoneCooldownMs) {
                    val sameTrackRecently = ids.any { spokenTrackTimestamps.containsKey(it) }
                    if (!sameTrackRecently) {
                        return "Short class/zone cooldown (${classZoneCooldownMs}ms)"
                    }
                }
            }
            return null
        }
        if (spokenSemanticTimestamps.containsKey(key)) {
            return "Recently spoken key ($key)"
        }
        return null
    }

    private fun submitSingleLocked(
        alert: AlertCandidate,
        useSpokenMessage: Boolean,
        unstartedTrackIds: MutableList<Int>
    ): Boolean {
        val now = clock()

        // Recover automatically if a previous utterance's completion callback never arrived
        recoverFromMissingCallbackLocked(now)?.let { unstartedTrackIds.addAll(it) }
        purgeExpiredSpokenKeysLocked(now)

        val spokenText = if (useSpokenMessage) alert.spokenMessage else alert.message
        latestProposedMessage = spokenText
        lastAssociatedTrackIds = alert.groupedTrackIds
        if (alert.escalationReason != null) {
            latestPriorityEscalationReason = alert.escalationReason
        }

        val key = getSemanticKey(alert)
        val blockReason = evaluateDuplicateBlockReasonLocked(alert, now)
        if (blockReason != null) {
            duplicateSuppressionCount++
            latestSuppressionReason = blockReason
            updateStateLocked()
            return false
        }

        // Clear earlier un-queued position records for legacy (trackId == null) alerts changing position
        if (alert.trackId == null) {
            val otherPositions = spokenSemanticTimestamps.keys.filter {
                it.startsWith("${alert.className}|", ignoreCase = true) && !it.equals(key, ignoreCase = true)
            }
            for (otherKey in otherPositions) {
                if (!activeOrPendingKeys.contains(otherKey)) {
                    spokenSemanticTimestamps.remove(otherKey)
                }
            }
        }

        val queued = QueuedSpeechAlert(
            alert = alert,
            semanticKey = key,
            enqueuedTimestampMs = now,
            sessionGeneration = currentSessionGeneration,
            trackIds = alert.groupedTrackIds,
            spokenText = spokenText
        )

        activeOrPendingKeys.add(key)
        latestSuppressionReason = null

        if (_activeAlert == null) {
            startSpeakingLocked(queued, now, unstartedTrackIds)
        } else {
            enqueueOrReplacePendingLocked(queued, now, unstartedTrackIds)
            updateStateLocked()
            Log.d(TAG, "Alert queued ($key). Queue size: ${pendingQueue.size}")
        }
        return true
    }

    private fun enqueueOrReplacePendingLocked(
        queued: QueuedSpeechAlert,
        now: Long,
        unstartedTrackIds: MutableList<Int>
    ) {
        // Evict stale or lower-priority obsolete obstacle announcements before queuing higher-relevance item
        val incomingRank = queued.alert.priority.toSpeechPriority().rank
        val iterator = pendingQueue.iterator()
        val kept = mutableListOf<QueuedSpeechAlert>()
        while (iterator.hasNext()) {
            val existing = iterator.next()
            val ageMs = now - existing.enqueuedTimestampMs
            if (ageMs > pendingAlertMaxAgeMs || existing.sessionGeneration != currentSessionGeneration) {
                activeOrPendingKeys.remove(existing.semanticKey)
                if (ageMs > pendingAlertMaxAgeMs) expiredAnnouncementCount++
                unstartedTrackIds.addAll(existing.trackIds)
                continue
            }
            val existingRank = existing.alert.priority.toSpeechPriority().rank
            val supersededByHigherPriority = queued.alert.priority.rank > existing.alert.priority.rank &&
                (queued.alert.escalationReason != null || incomingRank > existingRank)
            if (supersededByHigherPriority) {
                activeOrPendingKeys.remove(existing.semanticKey)
                unstartedTrackIds.addAll(existing.trackIds)
                latestSuppressionReason = "Superseded pending lower-priority alert (${existing.alert.className})"
                continue
            }
            kept.add(existing)
        }
        pendingQueue.clear()
        // If higher priority than existing queued items, place at front; otherwise preserve FIFO order
        if (kept.isNotEmpty() && incomingRank > kept.first().alert.priority.toSpeechPriority().rank) {
            pendingQueue.addLast(queued)
            kept.forEach { pendingQueue.addLast(it) }
        } else {
            kept.forEach { pendingQueue.addLast(it) }
            pendingQueue.addLast(queued)
        }
    }

    /**
     * Checks whether an active utterance has exceeded [activeUtteranceTimeoutMs] without a
     * completion/error callback and recovers cleanly by advancing the queue.
     */
    fun checkActiveTimeout(): Boolean {
        val unstartedTrackIds = mutableListOf<Int>()
        val timedOut = synchronized(lock) {
            recoverFromMissingCallbackLocked(clock())?.let {
                unstartedTrackIds.addAll(it)
                true
            } ?: false
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
        return timedOut
    }

    private fun recoverFromMissingCallbackLocked(now: Long): List<Int>? {
        val currentId = activeUtteranceId ?: return null
        if ((now - activeUtteranceStartedAtMs) >= activeUtteranceTimeoutMs) {
            Log.w(TAG, "Active utterance callback missing after ${now - activeUtteranceStartedAtMs}ms; recovering id=$currentId")
            return handleUtteranceFinishedLocked(
                recordCompleted = false,
                wasInterrupted = false,
                advanceQueue = true
            )
        }
        return null
    }

    private fun startSpeakingLocked(
        item: QueuedSpeechAlert,
        now: Long,
        unstartedTrackIds: MutableList<Int>
    ) {
        val ageMs = (now - item.enqueuedTimestampMs).coerceAtLeast(0L)
        val remainingTtlMs = (pendingAlertMaxAgeMs - ageMs).coerceAtLeast(1L)
        val controllerNow = speechController.currentClockMs()

        _activeAlert = item.alert
        _activeQueuedItem = item
        val utteranceId = SpeechIdGenerator.nextUtteranceId("visioneye_arb")
        activeUtteranceId = utteranceId
        activeUtteranceStartedAtMs = now
        activeUtteranceStarted = false
        activeUtteranceSessionGen = currentSessionGeneration
        updateStateLocked()

        val priority = item.alert.priority.toSpeechPriority()
        val event = SpeechEvent(
            id = utteranceId,
            message = item.spokenText,
            source = SpeechSource.OBSTACLE,
            priority = priority,
            createdAtMs = controllerNow,
            ttlMs = remainingTtlMs,
            deduplicationKey = item.semanticKey,
            mode = VisionMode.NAVIGATE,
            sessionId = activeSessionId
        )

        Log.d(TAG, "Speaking obstacle alert id=$utteranceId priority=$priority session=$activeSessionId")
        val submission = speechController.submit(event)
        if (submission.accepted) {
            // Track acceptance separately from started/completed playback; do NOT suppress permanently yet
            latestAcceptedMessage = item.spokenText
            updateStateLocked()
        } else if (activeUtteranceId == utteranceId) {
            // Rejected immediately (e.g. engine unavailable or suspended for listening): do not suppress future valid speech
            latestSuppressionReason = "Speech controller rejected (${submission.status.name})"
            unstartedTrackIds.addAll(
                handleUtteranceFinishedLocked(
                    recordCompleted = false,
                    wasInterrupted = false,
                    advanceQueue = false
                )
            )
        }
    }

    override fun onUtteranceStarted(utteranceId: String) {
        synchronized(lock) {
            if (utteranceId != activeUtteranceId || activeUtteranceSessionGen != currentSessionGeneration) {
                return
            }
            val now = clock()
            activeUtteranceStarted = true
            activeUtteranceStartedAtMs = now
            val item = _activeQueuedItem
            latestStartedMessage = item?.spokenText ?: _activeAlert?.message
            if (item != null) {
                lastAnnouncementAgeMs = (now - item.enqueuedTimestampMs).coerceAtLeast(0L)
                // Record spoken bookkeeping once actual playback has started
                recordSpokenMetadataLocked(item, now)
            }
            updateStateLocked()
        }
    }

    override fun onUtteranceCompleted(utteranceId: String) {
        val unstartedTrackIds: List<Int>
        synchronized(lock) {
            if (utteranceId != activeUtteranceId || activeUtteranceSessionGen != currentSessionGeneration) {
                return
            }
            Log.d(TAG, "Obstacle utterance completed: $utteranceId")
            unstartedTrackIds = handleUtteranceFinishedLocked(
                recordCompleted = true,
                wasInterrupted = false,
                advanceQueue = true
            )
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
    }

    override fun onUtteranceInterrupted(utteranceId: String) {
        val unstartedTrackIds: List<Int>
        synchronized(lock) {
            if (utteranceId != activeUtteranceId || activeUtteranceSessionGen != currentSessionGeneration) {
                return
            }
            Log.d(TAG, "Obstacle utterance interrupted: $utteranceId")
            unstartedTrackIds = handleUtteranceFinishedLocked(
                recordCompleted = false,
                wasInterrupted = true,
                advanceQueue = true
            )
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
    }

    override fun onUtteranceCancelled(utteranceId: String) {
        val unstartedTrackIds: List<Int>
        synchronized(lock) {
            if (utteranceId != activeUtteranceId || activeUtteranceSessionGen != currentSessionGeneration) {
                return
            }
            Log.d(TAG, "Obstacle utterance cancelled: $utteranceId")
            // Do not advance queue on explicit cancellation
            unstartedTrackIds = handleUtteranceFinishedLocked(
                recordCompleted = false,
                wasInterrupted = false,
                advanceQueue = false
            )
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
    }

    override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
        val unstartedTrackIds: List<Int>
        synchronized(lock) {
            if (utteranceId != activeUtteranceId || activeUtteranceSessionGen != currentSessionGeneration) {
                return
            }
            Log.w(TAG, "Obstacle utterance error: $errorCode for utteranceId: $utteranceId")
            unstartedTrackIds = handleUtteranceFinishedLocked(
                recordCompleted = false,
                wasInterrupted = false,
                advanceQueue = true
            )
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
    }

    private fun handleUtteranceFinishedLocked(
        recordCompleted: Boolean,
        wasInterrupted: Boolean,
        advanceQueue: Boolean
    ): List<Int> {
        val unstartedTrackIds = mutableListOf<Int>()
        val completedItem = _activeQueuedItem
        val completedAlert = _activeAlert
        val hadStarted = activeUtteranceStarted

        if (wasInterrupted) {
            interruptedAnnouncementCount++
        }
        if (recordCompleted && completedItem != null) {
            lastCompletedMessage = completedItem.spokenText
        }

        if (completedItem != null) {
            activeOrPendingKeys.remove(completedItem.semanticKey)
            if (recordCompleted || hadStarted) {
                recordSpokenMetadataLocked(completedItem, clock())
            } else {
                // Never started or completed: remove any premature key and allow re-announcing valid tracks
                spokenSemanticTimestamps.remove(completedItem.semanticKey)
                unstartedTrackIds.addAll(completedItem.trackIds)
            }
        } else if (completedAlert != null) {
            val key = getSemanticKey(completedAlert)
            activeOrPendingKeys.remove(key)
            if (recordCompleted || hadStarted) {
                recordSpokenKeyLocked(key, clock())
            }
        }

        _activeAlert = null
        _activeQueuedItem = null
        activeUtteranceId = null
        activeUtteranceStartedAtMs = 0L
        activeUtteranceStarted = false

        if (!advanceQueue) {
            updateStateLocked()
            return unstartedTrackIds
        }

        val now = clock()
        while (pendingQueue.isNotEmpty()) {
            val candidate = pendingQueue.removeFirst()
            val ageMs = now - candidate.enqueuedTimestampMs
            if (candidate.sessionGeneration != currentSessionGeneration) {
                activeOrPendingKeys.remove(candidate.semanticKey)
                unstartedTrackIds.addAll(candidate.trackIds)
                continue
            }
            if (ageMs <= pendingAlertMaxAgeMs) {
                startSpeakingLocked(candidate, now, unstartedTrackIds)
                return unstartedTrackIds
            } else {
                Log.d(TAG, "Dropping stale alert: age=${ageMs}ms > ${pendingAlertMaxAgeMs}ms")
                expiredAnnouncementCount++
                latestSuppressionReason = "Expired pending announcement (${ageMs}ms)"
                activeOrPendingKeys.remove(candidate.semanticKey)
                unstartedTrackIds.addAll(candidate.trackIds)
            }
        }

        updateStateLocked()
        return unstartedTrackIds
    }

    private fun evictStalePendingLocked(
        now: Long,
        activeTrackIds: Set<Int>,
        unstartedTrackIds: MutableList<Int>
    ) {
        if (pendingQueue.isEmpty()) return
        val kept = mutableListOf<QueuedSpeechAlert>()
        while (pendingQueue.isNotEmpty()) {
            val item = pendingQueue.removeFirst()
            val ageMs = now - item.enqueuedTimestampMs
            val allTracksMissing = item.trackIds.isNotEmpty() && item.trackIds.none { activeTrackIds.contains(it) }
            when {
                item.sessionGeneration != currentSessionGeneration -> {
                    activeOrPendingKeys.remove(item.semanticKey)
                    unstartedTrackIds.addAll(item.trackIds)
                }
                ageMs > pendingAlertMaxAgeMs -> {
                    expiredAnnouncementCount++
                    latestSuppressionReason = "Expired queued alert (${ageMs}ms)"
                    activeOrPendingKeys.remove(item.semanticKey)
                    unstartedTrackIds.addAll(item.trackIds)
                }
                allTracksMissing -> {
                    expiredAnnouncementCount++
                    latestSuppressionReason = "Evicted queued alert for disappeared track(s) ${item.trackIds}"
                    activeOrPendingKeys.remove(item.semanticKey)
                    unstartedTrackIds.addAll(item.trackIds)
                }
                else -> kept.add(item)
            }
        }
        kept.forEach { pendingQueue.addLast(it) }
    }

    private fun clearQueueAndTrackStateLocked(): List<Int> {
        val restored = mutableListOf<Int>()
        while (pendingQueue.isNotEmpty()) {
            restored.addAll(pendingQueue.removeFirst().trackIds)
        }
        if (!activeUtteranceStarted) {
            _activeQueuedItem?.let { restored.addAll(it.trackIds) }
        }
        activeOrPendingKeys.clear()
        spokenSemanticTimestamps.clear()
        spokenTrackTimestamps.clear()
        spokenClassZoneTimestamps.clear()
        _activeAlert = null
        _activeQueuedItem = null
        activeUtteranceId = null
        activeUtteranceStartedAtMs = 0L
        activeUtteranceStarted = false
        return restored
    }

    override fun clear(stopActiveSpeech: Boolean) {
        var shouldStopController = false
        var sessionToInvalidate: String? = null
        synchronized(lock) {
            shouldStopController = stopActiveSpeech && (_activeAlert != null || pendingQueue.isNotEmpty())
            sessionToInvalidate = activeSessionId
            clearQueueAndTrackStateLocked()
            updateStateLocked()
            Log.d(TAG, "SpeechEventArbitrator cleared.")
        }
        // Call outside lock so synchronous cancellation callbacks from SpeechController cannot deadlock
        if (shouldStopController) {
            speechController.stopForSource(SpeechSource.OBSTACLE)
        }
        sessionToInvalidate?.let { speechController.invalidateSession(it) }
    }

    override fun onTrackDisappeared(trackId: Int) {
        val unstartedTrackIds = mutableListOf<Int>()
        synchronized(lock) {
            spokenTrackTimestamps.remove(trackId)
            val trackPrefix = "t$trackId|"
            spokenSemanticTimestamps.entries.removeAll { (key, _) ->
                !activeOrPendingKeys.contains(key) && (
                    key.startsWith(trackPrefix) ||
                        key.contains("[$trackId]") ||
                        key.contains("[$trackId,") ||
                        key.contains(",$trackId,") ||
                        key.contains(",$trackId]")
                    )
            }
            if (pendingQueue.isNotEmpty()) {
                val kept = mutableListOf<QueuedSpeechAlert>()
                while (pendingQueue.isNotEmpty()) {
                    val item = pendingQueue.removeFirst()
                    if (item.trackIds == listOf(trackId)) {
                        activeOrPendingKeys.remove(item.semanticKey)
                        expiredAnnouncementCount++
                        unstartedTrackIds.add(trackId)
                    } else {
                        kept.add(item)
                    }
                }
                kept.forEach { pendingQueue.addLast(it) }
                updateStateLocked()
            }
        }
        if (unstartedTrackIds.isNotEmpty()) {
            notifyUnspokenTrackIds(unstartedTrackIds)
        }
    }

    override fun onAlertKeyDisappeared(
        className: String,
        position: HorizontalPosition,
        proximity: ProximityLevel
    ) {
        val targetKey = "${className}|${position.name}|${proximity.name}"
        synchronized(lock) {
            if (!activeOrPendingKeys.contains(targetKey)) {
                spokenSemanticTimestamps.entries.removeAll { it.key.equals(targetKey, ignoreCase = true) }
            }
        }
    }

    override fun onObjectDisappeared(className: String) {
        synchronized(lock) {
            val prefix = "$className|"
            val lowerClass = className.trim().lowercase()
            spokenSemanticTimestamps.entries.removeAll { (key, _) ->
                !activeOrPendingKeys.contains(key) &&
                    (key.startsWith(prefix, ignoreCase = true) || key.contains("|$lowerClass|", ignoreCase = true))
            }
            spokenClassZoneTimestamps.entries.removeAll { it.key.startsWith("$lowerClass|", ignoreCase = true) }
        }
    }

    private fun recordSpokenMetadataLocked(item: QueuedSpeechAlert, nowMs: Long) {
        recordSpokenKeyLocked(item.semanticKey, nowMs)
        for (tid in item.trackIds) {
            spokenTrackTimestamps[tid] = nowMs
        }
        if (item.trackIds.isNotEmpty()) {
            spokenClassZoneTimestamps[getClassZoneKey(item.alert)] = nowMs
        }
        // Keep bounded history
        if (spokenTrackTimestamps.size > MAX_SPOKEN_KEYS) {
            val oldest = spokenTrackTimestamps.minByOrNull { it.value }?.key
            if (oldest != null) spokenTrackTimestamps.remove(oldest)
        }
        if (spokenClassZoneTimestamps.size > MAX_SPOKEN_KEYS) {
            val oldest = spokenClassZoneTimestamps.minByOrNull { it.value }?.key
            if (oldest != null) spokenClassZoneTimestamps.remove(oldest)
        }
    }

    private fun recordSpokenKeyLocked(key: String, nowMs: Long) {
        spokenSemanticTimestamps[key] = nowMs
        if (spokenSemanticTimestamps.size > MAX_SPOKEN_KEYS) {
            purgeExpiredSpokenKeysLocked(nowMs)
            while (spokenSemanticTimestamps.size > MAX_SPOKEN_KEYS) {
                val oldestKey = spokenSemanticTimestamps.minByOrNull { it.value }?.key ?: break
                spokenSemanticTimestamps.remove(oldestKey)
            }
        }
    }

    private fun purgeExpiredSpokenKeysLocked(nowMs: Long) {
        val activeRetention = if (spokenTrackTimestamps.isNotEmpty()) {
            maxOf(spokenKeyRetentionMs, TRACK_ACTIVE_KEY_RETENTION_MS)
        } else {
            spokenKeyRetentionMs
        }
        if (activeRetention > 0L && spokenSemanticTimestamps.isNotEmpty()) {
            spokenSemanticTimestamps.entries.removeAll { (key, spokenAt) ->
                val ttl = if (key.startsWith("t") || key.startsWith("g[")) TRACK_ACTIVE_KEY_RETENTION_MS else spokenKeyRetentionMs
                !activeOrPendingKeys.contains(key) && ttl > 0L && (nowMs - spokenAt) >= ttl
            }
        }
        if (classZoneCooldownMs > 0L && spokenClassZoneTimestamps.isNotEmpty()) {
            spokenClassZoneTimestamps.entries.removeAll { (_, ts) -> (nowMs - ts) >= classZoneCooldownMs }
        }
    }

    private fun notifyUnspokenTrackIds(trackIds: List<Int>) {
        val cb = rejectedOrCancelledCallback ?: return
        if (trackIds.isEmpty()) return
        try {
            cb(trackIds.distinct())
        } catch (t: Throwable) {
            Log.w(TAG, "Error notifying un-spoken track callback", t)
        }
    }

    private fun updateStateLocked() {
        val activeText = _activeQueuedItem?.spokenText ?: _activeAlert?.message
        _state.value = SpeechArbitratorState(
            isSpeaking = _activeAlert != null,
            activeAlertMessage = activeText,
            queuedCount = pendingQueue.size,
            lastCompletedMessage = lastCompletedMessage,
            sessionId = activeSessionId,
            sessionGeneration = currentSessionGeneration,
            latestProposedMessage = latestProposedMessage,
            latestAcceptedMessage = latestAcceptedMessage,
            latestStartedMessage = latestStartedMessage,
            latestSuppressionReason = latestSuppressionReason,
            duplicateSuppressionCount = duplicateSuppressionCount,
            expiredAnnouncementCount = expiredAnnouncementCount,
            interruptedAnnouncementCount = interruptedAnnouncementCount,
            lastAnnouncementAgeMs = lastAnnouncementAgeMs,
            associatedTrackIds = lastAssociatedTrackIds,
            priorityEscalationReason = latestPriorityEscalationReason
        )
    }

    private fun getClassZoneKey(alert: AlertCandidate): String =
        "${alert.canonicalClassName}|${alert.position.name}|${alert.proximity.name}"

    private fun getSemanticKey(alert: AlertCandidate): String {
        if (alert.groupedTrackIds.size > 1) {
            val ids = alert.groupedTrackIds.sorted().joinToString(",")
            return "g[$ids]|${alert.canonicalClassName}|${alert.position.name}|${alert.proximity.name}"
        }
        val tid = alert.trackId
        if (tid != null) {
            return "t$tid|${alert.canonicalClassName}|${alert.position.name}|${alert.proximity.name}"
        }
        return "${alert.className}|${alert.position.name}|${alert.proximity.name}"
    }

    companion object {
        private const val TAG = "SpeechEventArbitrator"
        const val DEFAULT_SPOKEN_KEY_RETENTION_MS = 30_000L
        const val TRACK_ACTIVE_KEY_RETENTION_MS = 120_000L
        const val DEFAULT_CLASS_ZONE_COOLDOWN_MS = 2_500L
        private const val MAX_SPOKEN_KEYS = 64
        private const val MAX_SAME_CLASS_GROUP = 3
        private const val MAX_GROUPED_CLAUSES = 2
    }
}
