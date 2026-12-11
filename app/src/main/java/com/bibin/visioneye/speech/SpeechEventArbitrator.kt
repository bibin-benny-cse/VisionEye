package com.bibin.visioneye.speech

import android.util.Log
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.fusion.decision.ExpiredTrackInfo
import com.bibin.visioneye.fusion.decision.HazardLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

enum class WarningDeliveryOutcome {
    STARTED,
    COMPLETED,
    FAILED_OR_REJECTED,
    CANCELLED_OR_EXPIRED
}

/**
 * Representation of a speech alert queued for sequential vocalization.
 *
 * @property alert The candidate navigation alert.
 * @property semanticKey Stable unique deduplication key (e.g. "chair|LEFT|MEDIUM").
 * @property enqueuedTimestampMs Epoch millisecond when the alert was enqueued.
 * @property generation Analysis generation active when the alert was submitted.
 */
data class QueuedSpeechAlert(
    val alert: AlertCandidate,
    val semanticKey: String,
    val enqueuedTimestampMs: Long = System.currentTimeMillis(),
    val generation: Long = 0L
)

/**
 * Observable runtime diagnostic state of the [SpeechEventArbitrator].
 *
 * @property isSpeaking True if an utterance is currently being vocalized by TTS.
 * @property activeAlertMessage The message text of the currently active alert, if any.
 * @property queuedCount Number of pending alerts waiting in the sequential queue.
 * @property lastCompletedMessage Message text of the most recently finished utterance.
 */
data class SpeechArbitratorState(
    val isSpeaking: Boolean = false,
    val activeAlertMessage: String? = null,
    val queuedCount: Int = 0,
    val lastCompletedMessage: String? = null
)

/**
 * Authoritative single-channel speech arbitrator for obstacle alerts.
 *
 * Ensures only ONE obstacle message is vocalized at any time:
 * - Correlates utterance callbacks strictly with [activeUtteranceId] (ignoring unrelated callbacks).
 * - Arbitrates multiple selected alerts sequentially upon completion callbacks.
 * - Deduplicates incoming alerts against active, pending, and recently spoken keys.
 * - Drops stale queued alerts exceeding [pendingAlertMaxAgeMs] before playback.
 * - Handles interruption, cancellation, errors, and missing-callback timeout recovery cleanly.
 */
interface SpeechEventArbitrator {
    fun submit(alert: AlertCandidate): Boolean

    fun submit(alerts: List<AlertCandidate>) {
        for (alert in alerts) {
            submit(alert)
        }
    }

    fun submitForGeneration(alerts: List<AlertCandidate>, generation: Long) {
        submit(alerts)
    }

    val queuedCount: Int
    val isSpeaking: Boolean
    val activeAlert: AlertCandidate?
    val state: StateFlow<SpeechArbitratorState>

    fun clear(stopActiveSpeech: Boolean = true)

    fun invalidateGeneration(newGeneration: Long, stopActiveSpeech: Boolean = true) {
        clear(stopActiveSpeech)
    }

    fun onTracksExpired(expiredTracks: List<ExpiredTrackInfo>) {}

    fun resetSessionSpeechState(stopActiveSpeech: Boolean = false) {}

    fun setWarningDeliveryListener(listener: ((AlertCandidate, WarningDeliveryOutcome, Long) -> Unit)?) {}
}

/**
 * Production implementation of [SpeechEventArbitrator].
 *
 * Thread-safe, single-channel speech queue correlated by unique utterance IDs.
 */
class DefaultSpeechEventArbitrator(
    private val speechController: SpeechController,
    val pendingAlertMaxAgeMs: Long = 4000L,
    val activeUtteranceTimeoutMs: Long = 10000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
    initialGeneration: Long = 1L
) : SpeechEventArbitrator, SpeechUtteranceListener {

    private val lock = Any()
    private val pendingQueue = ArrayDeque<QueuedSpeechAlert>()
    private val activeOrPendingKeys = mutableSetOf<String>()
    private val spokenSemanticKeys = mutableSetOf<String>()
    private var _activeAlert: AlertCandidate? = null
    private var activeUtteranceId: String? = null
    private var activeUtteranceStartedAtMs: Long = 0L
    private var activeUtteranceGeneration: Long = initialGeneration
    private var lastCompletedMessage: String? = null
    private var activeGeneration: Long = initialGeneration
    @Volatile
    private var warningDeliveryListener: ((AlertCandidate, WarningDeliveryOutcome, Long) -> Unit)? = null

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

    override fun setWarningDeliveryListener(listener: ((AlertCandidate, WarningDeliveryOutcome, Long) -> Unit)?) {
        warningDeliveryListener = listener
    }

    private fun dispatchDeliveryNotifications(notifications: List<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>) {
        val listener = warningDeliveryListener ?: return
        for ((alert, outcome, generation) in notifications) {
            listener(alert, outcome, generation)
        }
    }

    override fun submit(alert: AlertCandidate): Boolean {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        val accepted = synchronized(lock) {
            submitLocked(alert, activeGeneration, notifications)
        }
        dispatchDeliveryNotifications(notifications)
        return accepted
    }

    override fun submitForGeneration(alerts: List<AlertCandidate>, generation: Long) {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        synchronized(lock) {
            if (generation != activeGeneration) {
                Log.d(TAG, "Rejecting stale obstacle speech batch for generation=$generation (active=$activeGeneration)")
                return
            }
            for (alert in alerts) {
                if (generation != activeGeneration) break
                submitLocked(alert, generation, notifications)
            }
        }
        dispatchDeliveryNotifications(notifications)
    }

    private fun submitLocked(
        alert: AlertCandidate,
        generation: Long,
        outNotifications: MutableList<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>
    ): Boolean {
        val now = clock()

        // Recover automatically if a previous utterance's completion callback never arrived
        recoverFromMissingCallbackLocked(now, outNotifications)

        val key = getSemanticKey(alert)

        // Do not add if identical semantic alert is currently active, pending, or already spoken in session
        if (activeOrPendingKeys.contains(key) || spokenSemanticKeys.contains(key)) {
            Log.d(TAG, "Duplicate alert rejected (active/queued/spoken): $key")
            return false
        }

        // Remove stale pending lower-hazard alerts for the same track when escalating to URGENT
        if (alert.hazardLevel == HazardLevel.URGENT && alert.trackId != null) {
            val iter = pendingQueue.iterator()
            while (iter.hasNext()) {
                val queuedItem = iter.next()
                if (queuedItem.alert.trackId == alert.trackId && queuedItem.alert.hazardLevel.rank < alert.hazardLevel.rank) {
                    iter.remove()
                    activeOrPendingKeys.remove(queuedItem.semanticKey)
                    outNotifications.add(Triple(queuedItem.alert, WarningDeliveryOutcome.CANCELLED_OR_EXPIRED, queuedItem.generation))
                }
            }
        }

        // If an object transitions to a new position/proximity/hazard, clear earlier spoken keys for that track/class
        val prefix = trackKeyPrefix(alert)
        val otherStates = spokenSemanticKeys.filter {
            it.startsWith(prefix, ignoreCase = true) && !it.equals(key, ignoreCase = true)
        }
        for (otherKey in otherStates) {
            if (!activeOrPendingKeys.contains(otherKey)) {
                spokenSemanticKeys.remove(otherKey)
            }
        }

        val queued = QueuedSpeechAlert(
            alert = alert,
            semanticKey = key,
            enqueuedTimestampMs = now,
            generation = generation
        )

        activeOrPendingKeys.add(key)

        val currentActive = _activeAlert
        val shouldPreemptLowerActive = currentActive != null &&
            alert.hazardLevel == HazardLevel.URGENT &&
            currentActive.hazardLevel.rank < HazardLevel.URGENT.rank

        if (currentActive == null || shouldPreemptLowerActive) {
            if (currentActive != null) {
                activeOrPendingKeys.remove(getSemanticKey(currentActive))
                outNotifications.add(Triple(currentActive, WarningDeliveryOutcome.CANCELLED_OR_EXPIRED, activeUtteranceGeneration))
                _activeAlert = null
                activeUtteranceId = null
                activeUtteranceStartedAtMs = 0L
            }
            // Escalate urgent hazard immediately; DefaultSpeechController arbitrates priority preemption safely.
            startSpeakingLocked(queued, now, outNotifications)
        } else {
            pendingQueue.addLast(queued)
            updateStateLocked()
            Log.d(TAG, "Alert queued ($key). Queue size: ${pendingQueue.size}")
        }
        return true
    }

    /**
     * Checks whether an active utterance has exceeded [activeUtteranceTimeoutMs] without a
     * completion/error callback and recovers cleanly by advancing the queue.
     */
    fun checkActiveTimeout(): Boolean {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        val recovered = synchronized(lock) {
            recoverFromMissingCallbackLocked(clock(), notifications)
        }
        dispatchDeliveryNotifications(notifications)
        return recovered
    }

    private fun recoverFromMissingCallbackLocked(
        now: Long,
        outNotifications: MutableList<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>
    ): Boolean {
        val currentId = activeUtteranceId ?: return false
        if ((now - activeUtteranceStartedAtMs) >= activeUtteranceTimeoutMs) {
            Log.w(TAG, "Active utterance callback missing after ${now - activeUtteranceStartedAtMs}ms; recovering id=$currentId")
            handleUtteranceFinishedLocked(
                recordCompleted = false,
                outcome = WarningDeliveryOutcome.FAILED_OR_REJECTED,
                advanceQueue = true,
                outNotifications = outNotifications
            )
            return true
        }
        return false
    }

    private fun startSpeakingLocked(
        item: QueuedSpeechAlert,
        now: Long,
        outNotifications: MutableList<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>
    ) {
        _activeAlert = item.alert
        val utteranceId = SpeechIdGenerator.nextUtteranceId("visioneye_arb")
        activeUtteranceId = utteranceId
        activeUtteranceStartedAtMs = now
        activeUtteranceGeneration = item.generation
        // Do NOT mark spokenSemanticKeys here; wait until onUtteranceCompleted confirms playback.
        updateStateLocked()

        val priority = item.alert.priority.toSpeechPriority()
        val event = SpeechEvent(
            id = utteranceId,
            message = item.alert.message,
            source = SpeechSource.OBSTACLE,
            priority = priority,
            createdAtMs = item.enqueuedTimestampMs,
            ttlMs = pendingAlertMaxAgeMs,
            deduplicationKey = item.semanticKey,
            mode = VisionMode.NAVIGATE,
            sessionId = "obstacle_gen_${item.generation}",
            isIntentionalRepeat = item.alert.isEscalation || item.alert.hazardLevel == HazardLevel.URGENT
        )

        Log.d(TAG, "Speaking obstacle alert id=$utteranceId priority=$priority")
        val submission = speechController.submit(event)
        if (!submission.accepted && activeUtteranceId == utteranceId) {
            // Rejected immediately (e.g. engine unavailable or suspended for listening): do not stay stuck or pretend spoken
            handleUtteranceFinishedLocked(
                recordCompleted = false,
                outcome = WarningDeliveryOutcome.FAILED_OR_REJECTED,
                advanceQueue = false,
                outNotifications = outNotifications
            )
        }
    }

    override fun onUtteranceStarted(utteranceId: String) {
        var startedPair: Triple<AlertCandidate, WarningDeliveryOutcome, Long>? = null
        synchronized(lock) {
            if (utteranceId != activeUtteranceId) return
            activeUtteranceStartedAtMs = clock()
            _activeAlert?.let { alert ->
                startedPair = Triple(alert, WarningDeliveryOutcome.STARTED, activeUtteranceGeneration)
            }
        }
        startedPair?.let { dispatchDeliveryNotifications(listOf(it)) }
    }

    override fun onUtteranceCompleted(utteranceId: String) {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        synchronized(lock) {
            if (utteranceId != activeUtteranceId) {
                return
            }
            Log.d(TAG, "Obstacle utterance completed: $utteranceId")
            handleUtteranceFinishedLocked(
                recordCompleted = true,
                outcome = WarningDeliveryOutcome.COMPLETED,
                advanceQueue = true,
                outNotifications = notifications
            )
        }
        dispatchDeliveryNotifications(notifications)
    }

    override fun onUtteranceInterrupted(utteranceId: String) {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        synchronized(lock) {
            if (utteranceId != activeUtteranceId) {
                return
            }
            Log.d(TAG, "Obstacle utterance interrupted: $utteranceId")
            handleUtteranceFinishedLocked(
                recordCompleted = false,
                outcome = WarningDeliveryOutcome.CANCELLED_OR_EXPIRED,
                advanceQueue = true,
                outNotifications = notifications
            )
        }
        dispatchDeliveryNotifications(notifications)
    }

    override fun onUtteranceCancelled(utteranceId: String) {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        synchronized(lock) {
            if (utteranceId != activeUtteranceId) {
                return
            }
            Log.d(TAG, "Obstacle utterance cancelled: $utteranceId")
            // Do not advance queue on explicit cancellation
            handleUtteranceFinishedLocked(
                recordCompleted = false,
                outcome = WarningDeliveryOutcome.CANCELLED_OR_EXPIRED,
                advanceQueue = false,
                outNotifications = notifications
            )
        }
        dispatchDeliveryNotifications(notifications)
    }

    override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        synchronized(lock) {
            if (utteranceId != activeUtteranceId) {
                return
            }
            Log.w(TAG, "Obstacle utterance error: $errorCode for utteranceId: $utteranceId")
            handleUtteranceFinishedLocked(
                recordCompleted = false,
                outcome = WarningDeliveryOutcome.FAILED_OR_REJECTED,
                advanceQueue = true,
                outNotifications = notifications
            )
        }
        dispatchDeliveryNotifications(notifications)
    }

    private fun handleUtteranceFinishedLocked(
        recordCompleted: Boolean,
        outcome: WarningDeliveryOutcome,
        advanceQueue: Boolean,
        outNotifications: MutableList<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>
    ) {
        val completed = _activeAlert
        val completedGen = activeUtteranceGeneration
        if (recordCompleted && completed != null) {
            lastCompletedMessage = completed.message
        }
        completed?.let {
            val key = getSemanticKey(it)
            activeOrPendingKeys.remove(key)
            if (recordCompleted) {
                spokenSemanticKeys.add(key)
            }
            outNotifications.add(Triple(it, outcome, completedGen))
        }
        _activeAlert = null
        activeUtteranceId = null
        activeUtteranceStartedAtMs = 0L

        if (!advanceQueue) {
            updateStateLocked()
            return
        }

        drainNextPendingLocked(outNotifications)
    }

    private fun drainNextPendingLocked(
        outNotifications: MutableList<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>
    ) {
        val now = clock()
        while (pendingQueue.isNotEmpty()) {
            val candidate = pendingQueue.removeFirst()
            val ageMs = now - candidate.enqueuedTimestampMs
            if (ageMs <= pendingAlertMaxAgeMs) {
                startSpeakingLocked(candidate, now, outNotifications)
                return
            } else {
                Log.d(TAG, "Dropping stale alert: age=${ageMs}ms > ${pendingAlertMaxAgeMs}ms")
                activeOrPendingKeys.remove(candidate.semanticKey)
                outNotifications.add(Triple(candidate.alert, WarningDeliveryOutcome.CANCELLED_OR_EXPIRED, candidate.generation))
            }
        }

        updateStateLocked()
    }

    override fun clear(stopActiveSpeech: Boolean) {
        val nextGen = synchronized(lock) { activeGeneration + 1L }
        invalidateGeneration(newGeneration = nextGen, stopActiveSpeech = stopActiveSpeech)
    }

    override fun invalidateGeneration(newGeneration: Long, stopActiveSpeech: Boolean) {
        var shouldStopController = false
        val preservedSessionId = "obstacle_gen_$newGeneration"
        synchronized(lock) {
            if (newGeneration < activeGeneration) {
                Log.d(TAG, "Ignoring out-of-order speech invalidation gen=$newGeneration < active=$activeGeneration")
                return
            }
            activeGeneration = newGeneration
            shouldStopController = stopActiveSpeech && (_activeAlert != null || pendingQueue.isNotEmpty())
            pendingQueue.clear()
            activeOrPendingKeys.clear()
            spokenSemanticKeys.clear()
            _activeAlert = null
            activeUtteranceId = null
            activeUtteranceStartedAtMs = 0L
            updateStateLocked()
            Log.d(TAG, "SpeechEventArbitrator invalidated/cleared for gen=$newGeneration.")
        }
        // Call outside lock and exclude any newly active generation session so out-of-order stops cannot preempt it
        if (shouldStopController) {
            speechController.stopForSourceExcludingSession(SpeechSource.OBSTACLE, preservedSessionId)
        }
    }

    override fun resetSessionSpeechState(stopActiveSpeech: Boolean) {
        var shouldStop = false
        val preservedSessionId: String
        synchronized(lock) {
            preservedSessionId = "obstacle_gen_$activeGeneration"
            shouldStop = stopActiveSpeech && (_activeAlert != null || pendingQueue.isNotEmpty())
            pendingQueue.clear()
            activeOrPendingKeys.clear()
            spokenSemanticKeys.clear()
            _activeAlert = null
            activeUtteranceId = null
            activeUtteranceStartedAtMs = 0L
            updateStateLocked()
        }
        if (shouldStop) {
            speechController.stopForSourceExcludingSession(SpeechSource.OBSTACLE, preservedSessionId)
        }
    }

    override fun onTracksExpired(expiredTracks: List<ExpiredTrackInfo>) {
        if (expiredTracks.isEmpty()) return
        val expiredTrackIds = expiredTracks.map { it.trackId }.toSet()
        var utteranceToCancel: String? = null
        val notifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
        synchronized(lock) {
            for (exp in expiredTracks) {
                val trackPrefix = "t${exp.trackId}|"
                spokenSemanticKeys.removeAll { it.startsWith(trackPrefix, ignoreCase = true) }
                activeOrPendingKeys.removeAll { it.startsWith(trackPrefix, ignoreCase = true) }
            }
            val iter = pendingQueue.iterator()
            while (iter.hasNext()) {
                val queued = iter.next()
                if (queued.alert.trackId != null && queued.alert.trackId in expiredTrackIds) {
                    iter.remove()
                    activeOrPendingKeys.remove(queued.semanticKey)
                    notifications.add(Triple(queued.alert, WarningDeliveryOutcome.CANCELLED_OR_EXPIRED, queued.generation))
                }
            }
            val currentActive = _activeAlert
            if (currentActive?.trackId != null && currentActive.trackId in expiredTrackIds) {
                utteranceToCancel = activeUtteranceId
                activeOrPendingKeys.remove(getSemanticKey(currentActive))
                notifications.add(Triple(currentActive, WarningDeliveryOutcome.CANCELLED_OR_EXPIRED, activeUtteranceGeneration))
                _activeAlert = null
                activeUtteranceId = null
                activeUtteranceStartedAtMs = 0L
            }
            updateStateLocked()
        }
        dispatchDeliveryNotifications(notifications)
        utteranceToCancel?.let { id ->
            speechController.cancelUtterance(id)
            val followUpNotifications = mutableListOf<Triple<AlertCandidate, WarningDeliveryOutcome, Long>>()
            synchronized(lock) {
                if (_activeAlert == null && pendingQueue.isNotEmpty()) {
                    drainNextPendingLocked(followUpNotifications)
                }
            }
            dispatchDeliveryNotifications(followUpNotifications)
        }
    }

    fun onObjectDisappeared(className: String) {
        synchronized(lock) {
            spokenSemanticKeys.removeAll {
                it.startsWith("${className.lowercase()}|", ignoreCase = true) ||
                    it.contains("|${className}|", ignoreCase = true)
            }
        }
    }

    private fun updateStateLocked() {
        _state.value = SpeechArbitratorState(
            isSpeaking = _activeAlert != null,
            activeAlertMessage = _activeAlert?.message,
            queuedCount = pendingQueue.size,
            lastCompletedMessage = lastCompletedMessage
        )
    }

    private fun trackKeyPrefix(alert: AlertCandidate): String =
        alert.trackId?.let { "t$it|" } ?: "${alert.className.lowercase()}|"

    private fun getSemanticKey(alert: AlertCandidate): String =
        "${trackKeyPrefix(alert)}${alert.className}|${alert.position.name}|${alert.proximity.name}|${alert.hazardLevel.name}"

    companion object {
        private const val TAG = "SpeechEventArbitrator"
    }
}
