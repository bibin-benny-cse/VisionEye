package com.bibin.visioneye.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import com.bibin.visioneye.core.mode.ModeChangeListener
import com.bibin.visioneye.core.mode.VisionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.PriorityQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Observable runtime status of the on-device Text-To-Speech engine.
 */
enum class TtsStatus {
    UNINITIALIZED,
    INITIALIZING,
    READY,
    SPEAKING,
    ERROR,
    DISABLED
}

/**
 * Production centralized [SpeechController] managing a single shared [SpeechEngine],
 * unified priority arbitration, utterance lifecycle correlation, watchdog recovery,
 * mode-transition cleanup, and voice-listening coordination.
 */
class DefaultSpeechController(
    private val speechEngine: SpeechEngine,
    var speechRate: Float = 1.05f,
    var speechPitch: Float = 1.0f,
    initialMode: VisionMode? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val dedupWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS,
    private val maxPendingQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    private val scheduler: ScheduledExecutorService = defaultWatchdogScheduler(),
    private val watchdogTimeoutMsProvider: (SpeechEvent) -> Long = { event ->
        max(MIN_WATCHDOG_TIMEOUT_MS, event.message.length * PER_CHAR_WATCHDOG_MS)
    }
) : SpeechController, SpeechEngineListener, ModeChangeListener {

    constructor(
        context: Context,
        speechRate: Float = 1.05f,
        speechPitch: Float = 1.0f,
        initialMode: VisionMode? = null
    ) : this(
        speechEngine = AndroidTtsSpeechEngine(context.applicationContext, speechRate, speechPitch),
        speechRate = speechRate,
        speechPitch = speechPitch,
        initialMode = initialMode
    )

    private data class QueuedEntry(
        val event: SpeechEvent,
        val sequence: Long,
        val acceptedAtMs: Long
    ) : Comparable<QueuedEntry> {
        override fun compareTo(other: QueuedEntry): Int {
            val priorityCmp = other.event.priority.rank.compareTo(this.event.priority.rank)
            if (priorityCmp != 0) return priorityCmp
            return this.sequence.compareTo(other.sequence)
        }
    }

    private data class ActiveUtterance(
        val entry: QueuedEntry,
        val startedAtMs: Long?,
        var watchdogFuture: ScheduledFuture<*>? = null
    )

    private enum class ListenerEventType {
        STARTED,
        COMPLETED,
        INTERRUPTED,
        CANCELLED,
        ERROR
    }

    private data class ListenerNotification(
        val type: ListenerEventType,
        val utteranceId: String,
        val errorCode: Int? = null
    )

    private val lock = Any()
    private val sequenceCounter = AtomicLong(0L)
    private val pendingQueue = PriorityQueue<QueuedEntry>()
    private val utteranceListeners = CopyOnWriteArrayList<SpeechUtteranceListener>()

    // Tracks recent spoken deduplication keys / normalized texts to avoid repetition floods
    private val recentDeduplicationTimestamps = mutableMapOf<String, Long>()
    private val invalidatedSessionIds = mutableSetOf<String>()
    private val activeSessionIds = mutableMapOf<VisionMode, String>()

    private var currentActiveMode: VisionMode? = initialMode
    private var activeUtterance: ActiveUtterance? = null
    private var nonCriticalSuspended = false
    private var isVoiceListeningActive = false
    private var safetyInterruptedListening = false

    private val _ttsStatus = MutableStateFlow(TtsStatus.INITIALIZING)
    val ttsStatus: StateFlow<TtsStatus> = _ttsStatus.asStateFlow()

    private val _coordinationState = MutableStateFlow(
        SpeechCoordinationState(ttsStatus = TtsStatus.INITIALIZING)
    )
    override val coordinationState: StateFlow<SpeechCoordinationState> = _coordinationState.asStateFlow()

    private val _diagnostics = MutableStateFlow(SpeechDiagnostics())
    val diagnostics: StateFlow<SpeechDiagnostics> = _diagnostics.asStateFlow()

    init {
        initialMode?.let { mode ->
            activeSessionIds[mode] = SpeechIdGenerator.nextSessionId(mode)
        }
        speechEngine.initialize(this)
    }

    override fun currentClockMs(): Long = clock()

    override fun currentSessionId(mode: VisionMode): String? = synchronized(lock) {
        activeSessionIds[mode]
    }

    fun currentSessionIdFor(mode: VisionMode): String? = currentSessionId(mode)

    override fun invalidateSession(sessionId: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            invalidatedSessionIds.add(sessionId)
            val affectedModes = activeSessionIds.entries
                .filter { it.value == sessionId }
                .map { it.key }
            for (mode in affectedModes) {
                activeSessionIds[mode] = SpeechIdGenerator.nextSessionId(mode)
            }
            cancelPendingMatchingLocked(
                predicate = { it.sessionId == sessionId && it.priority < SpeechPriority.IMMEDIATE_SAFETY },
                notifications = notifications
            )
            val current = activeUtterance
            if (current != null &&
                current.entry.event.sessionId == sessionId &&
                current.entry.event.priority < SpeechPriority.IMMEDIATE_SAFETY
            ) {
                cancelActiveLocked(current, notifications)
                drainNextLocked(notifications)
            } else {
                updateStateSnapshotsLocked(lifecycleState = "SESSION_INVALIDATED")
            }
        }
        dispatchNotifications(notifications)
    }

    override fun addUtteranceListener(listener: SpeechUtteranceListener) {
        utteranceListeners.addIfAbsent(listener)
    }

    override fun removeUtteranceListener(listener: SpeechUtteranceListener) {
        utteranceListeners.remove(listener)
    }

    override fun onEngineReady() {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            if (_ttsStatus.value == TtsStatus.DISABLED) return
            speechEngine.setSpeechRate(speechRate)
            speechEngine.setPitch(speechPitch)
            _ttsStatus.value = TtsStatus.READY
            updateStateSnapshotsLocked(lifecycleState = "READY")
            logSafe("Engine ready; pendingQueue=${pendingQueue.size}")
            drainNextLocked(notifications)
        }
        dispatchNotifications(notifications)
    }

    override fun onEngineInitFailed(reason: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            if (_ttsStatus.value == TtsStatus.DISABLED) return
            _ttsStatus.value = TtsStatus.ERROR
            activeUtterance?.watchdogFuture?.cancel(false)
            activeUtterance?.let {
                notifications.add(ListenerNotification(ListenerEventType.ERROR, it.entry.event.id, ERROR_TTS_UNAVAILABLE))
            }
            activeUtterance = null
            while (pendingQueue.isNotEmpty()) {
                val dropped = pendingQueue.poll() ?: break
                notifications.add(ListenerNotification(ListenerEventType.ERROR, dropped.event.id, ERROR_TTS_UNAVAILABLE))
                incrementErrorCountLocked()
            }
            updateStateSnapshotsLocked(lifecycleState = "ERROR")
            logSafe("Engine init failed: $reason")
        }
        dispatchNotifications(notifications)
    }

    override fun speak(utterance: String, priority: SpeechPriority) {
        speak(utterance, priority, SpeechIdGenerator.nextUtteranceId())
    }

    override fun speak(utterance: String, priority: SpeechPriority, utteranceId: String) {
        val resolvedId = utteranceId.ifBlank { SpeechIdGenerator.nextUtteranceId() }
        submit(
            SpeechEvent(
                id = resolvedId,
                message = utterance,
                source = SpeechSource.SYSTEM,
                priority = priority
            )
        )
    }

    override fun submit(event: SpeechEvent): SpeechSubmissionResult {
        val cleanText = event.message.trim()
        if (cleanText.isEmpty()) {
            return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.REJECTED_INVALID)
        }
        val normalizedEvent = if (cleanText != event.message) event.copy(message = cleanText) else event

        val notifications = mutableListOf<ListenerNotification>()
        val result: SpeechSubmissionResult

        synchronized(lock) {
            val now = clock()
            purgeExpiredPendingLocked(now, notifications)

            val status = _ttsStatus.value
            if (status == TtsStatus.DISABLED || status == TtsStatus.ERROR) {
                incrementErrorCountLocked()
                updateStateSnapshotsLocked(lastEvent = normalizedEvent, lifecycleState = "UNAVAILABLE")
                notifications.add(ListenerNotification(ListenerEventType.ERROR, normalizedEvent.id, ERROR_TTS_UNAVAILABLE))
                result = SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.ENGINE_UNAVAILABLE)
            } else if (normalizedEvent.isExpired(now)) {
                _diagnostics.value = _diagnostics.value.copy(
                    expiredCount = _diagnostics.value.expiredCount + 1,
                    lastEventSource = normalizedEvent.source,
                    lastEventPriority = normalizedEvent.priority,
                    lastLifecycleState = "EXPIRED"
                )
                result = SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.REJECTED_EXPIRED)
            } else if (isInactiveModeOrSessionLocked(normalizedEvent)) {
                _diagnostics.value = _diagnostics.value.copy(
                    suppressedCount = _diagnostics.value.suppressedCount + 1,
                    lastEventSource = normalizedEvent.source,
                    lastEventPriority = normalizedEvent.priority,
                    lastLifecycleState = "INACTIVE_MODE_REJECTED"
                )
                result = SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.REJECTED_INACTIVE_MODE)
            } else if (nonCriticalSuspended && normalizedEvent.priority < SpeechPriority.IMMEDIATE_SAFETY) {
                _diagnostics.value = _diagnostics.value.copy(
                    suppressedCount = _diagnostics.value.suppressedCount + 1,
                    lastEventSource = normalizedEvent.source,
                    lastEventPriority = normalizedEvent.priority,
                    lastLifecycleState = "SUSPENDED_FOR_LISTENING"
                )
                result = SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.SUPPRESSED_LISTENING)
            } else if (isDuplicateLocked(normalizedEvent, now)) {
                _diagnostics.value = _diagnostics.value.copy(
                    suppressedCount = _diagnostics.value.suppressedCount + 1,
                    lastEventSource = normalizedEvent.source,
                    lastEventPriority = normalizedEvent.priority,
                    lastLifecycleState = "SUPPRESSED_DUPLICATE"
                )
                result = SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.SUPPRESSED_DUPLICATE)
            } else {
                // Record safety interruption if voice listening is currently active
                if (normalizedEvent.priority == SpeechPriority.IMMEDIATE_SAFETY && isVoiceListeningActive) {
                    safetyInterruptedListening = true
                }

                val entry = QueuedEntry(
                    event = normalizedEvent,
                    sequence = sequenceCounter.incrementAndGet(),
                    acceptedAtMs = now
                )
                _diagnostics.value = _diagnostics.value.copy(
                    acceptedCount = _diagnostics.value.acceptedCount + 1,
                    lastEventSource = normalizedEvent.source,
                    lastEventPriority = normalizedEvent.priority
                )

                if (status == TtsStatus.INITIALIZING) {
                    enqueueWithCapacityLocked(entry, notifications)
                    updateStateSnapshotsLocked(lastEvent = normalizedEvent, lifecycleState = "QUEUED_FOR_INIT")
                    result = SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.QUEUED_FOR_INIT)
                } else {
                    val currentActive = activeUtterance
                    if (currentActive == null) {
                        val started = startEntryLocked(entry, now, notifications)
                        result = if (started) {
                            SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY)
                        } else {
                            SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.ENGINE_UNAVAILABLE)
                        }
                    } else if (shouldPreemptActiveLocked(currentActive.entry.event, normalizedEvent)) {
                        preemptActiveLocked(currentActive, notifications)
                        if (normalizedEvent.interruptionPolicy == SpeechInterruptionPolicy.FLUSH_NON_CRITICAL &&
                            normalizedEvent.priority == SpeechPriority.IMMEDIATE_SAFETY
                        ) {
                            flushPendingBelowPriorityLocked(SpeechPriority.IMMEDIATE_SAFETY, notifications)
                        }
                        val started = startEntryLocked(entry, now, notifications)
                        result = if (started) {
                            SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.PREEMPTED_ACTIVE)
                        } else {
                            SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.ENGINE_UNAVAILABLE)
                        }
                    } else {
                        if (normalizedEvent.priority == SpeechPriority.IMMEDIATE_SAFETY &&
                            normalizedEvent.interruptionPolicy == SpeechInterruptionPolicy.FLUSH_NON_CRITICAL
                        ) {
                            flushPendingBelowPriorityLocked(SpeechPriority.IMMEDIATE_SAFETY, notifications)
                        }
                        val enqueued = enqueueWithCapacityLocked(entry, notifications)
                        updateStateSnapshotsLocked(
                            lastEvent = normalizedEvent,
                            lifecycleState = if (enqueued) "QUEUED" else "DROPPED_QUEUE_FULL"
                        )
                        result = if (enqueued) {
                            SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.QUEUED)
                        } else {
                            SpeechSubmissionResult(normalizedEvent.id, SpeechSubmissionStatus.SUPPRESSED_DUPLICATE)
                        }
                    }
                }
            }
        }

        dispatchNotifications(notifications)
        return result
    }

    override fun stop() {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            // Preserve active/pending IMMEDIATE_SAFETY speech; stop all non-critical speech
            cancelPendingMatchingLocked(
                predicate = { it.priority < SpeechPriority.IMMEDIATE_SAFETY },
                notifications = notifications
            )
            val current = activeUtterance
            if (current != null && current.entry.event.priority < SpeechPriority.IMMEDIATE_SAFETY) {
                cancelActiveLocked(current, notifications)
                drainNextLocked(notifications)
            } else {
                updateStateSnapshotsLocked(lifecycleState = "STOPPED_NON_CRITICAL")
            }
        }
        dispatchNotifications(notifications)
    }

    /**
     * Explicitly stops ALL active and pending speech, including [SpeechPriority.IMMEDIATE_SAFETY].
     */
    fun stopAll() {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            cancelPendingMatchingLocked(predicate = { true }, notifications = notifications)
            activeUtterance?.let { cancelActiveLocked(it, notifications) }
            updateStateSnapshotsLocked(lifecycleState = "STOPPED_ALL")
        }
        dispatchNotifications(notifications)
    }

    override fun stopForMode(mode: VisionMode) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            cancelPendingMatchingLocked(
                predicate = { it.mode == mode && it.priority < SpeechPriority.IMMEDIATE_SAFETY },
                notifications = notifications
            )
            val current = activeUtterance
            if (current != null &&
                current.entry.event.mode == mode &&
                current.entry.event.priority < SpeechPriority.IMMEDIATE_SAFETY
            ) {
                cancelActiveLocked(current, notifications)
                drainNextLocked(notifications)
            } else {
                updateStateSnapshotsLocked(lifecycleState = "MODE_STOP_${mode.name}")
            }
        }
        dispatchNotifications(notifications)
    }

    override fun stopForSource(source: SpeechSource) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            val allowCancelSafety = source == SpeechSource.SOS
            cancelPendingMatchingLocked(
                predicate = {
                    it.source == source &&
                        (allowCancelSafety || it.priority < SpeechPriority.IMMEDIATE_SAFETY)
                },
                notifications = notifications
            )
            val current = activeUtterance
            if (current != null &&
                current.entry.event.source == source &&
                (allowCancelSafety || current.entry.event.priority < SpeechPriority.IMMEDIATE_SAFETY)
            ) {
                cancelActiveLocked(current, notifications)
                drainNextLocked(notifications)
            } else {
                updateStateSnapshotsLocked(lifecycleState = "SOURCE_STOP_${source.name}")
            }
        }
        dispatchNotifications(notifications)
    }

    override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            activeSessionIds[previousMode]?.let { invalidatedSessionIds.add(it) }
            val newSessionId = SpeechIdGenerator.nextSessionId(newMode)
            activeSessionIds[newMode] = newSessionId
            currentActiveMode = newMode

            // Remove obsolete pending announcements from previousMode while preserving IMMEDIATE_SAFETY
            cancelPendingMatchingLocked(
                predicate = { it.mode == previousMode && it.priority < SpeechPriority.IMMEDIATE_SAFETY },
                notifications = notifications
            )

            // Stop active non-critical utterance only if it belonged to previousMode
            val current = activeUtterance
            if (current != null &&
                current.entry.event.mode == previousMode &&
                current.entry.event.priority < SpeechPriority.IMMEDIATE_SAFETY
            ) {
                cancelActiveLocked(current, notifications)
                drainNextLocked(notifications)
            } else {
                updateStateSnapshotsLocked(lifecycleState = "MODE_${newMode.name}")
            }
            logSafe("Mode changed $previousMode -> $newMode; queueSize=${pendingQueue.size}")
        }
        dispatchNotifications(notifications)
    }

    override fun suspendNonCriticalSpeech(reason: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            nonCriticalSuspended = true
            // Evict pending non-critical obstacle alerts so stale warnings cannot resume after listening
            cancelPendingMatchingLocked(
                predicate = { it.source == SpeechSource.OBSTACLE && it.priority < SpeechPriority.IMMEDIATE_SAFETY },
                notifications = notifications
            )
            val current = activeUtterance
            if (current != null && current.entry.event.priority < SpeechPriority.IMMEDIATE_SAFETY) {
                cancelActiveLocked(current, notifications)
            }
            updateStateSnapshotsLocked(lifecycleState = "SUSPENDED:$reason")
        }
        dispatchNotifications(notifications)
    }

    override fun resumeNonCriticalSpeech() {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            nonCriticalSuspended = false
            updateStateSnapshotsLocked(lifecycleState = "RESUMED")
            if (activeUtterance == null) {
                drainNextLocked(notifications)
            }
        }
        dispatchNotifications(notifications)
    }

    override fun notifyListeningActive(active: Boolean) {
        synchronized(lock) {
            isVoiceListeningActive = active
            if (!active) {
                safetyInterruptedListening = false
            }
            updateStateSnapshotsLocked()
        }
    }

    override fun acknowledgeSafetyInterruption() {
        synchronized(lock) {
            safetyInterruptedListening = false
            updateStateSnapshotsLocked()
        }
    }

    override fun onUtteranceStarted(utteranceId: String) {
        var shouldNotify = false
        synchronized(lock) {
            val active = activeUtterance ?: return
            if (active.entry.event.id != utteranceId) {
                return
            }
            val now = clock()
            val waitMs = (now - active.entry.acceptedAtMs).coerceAtLeast(0L)
            activeUtterance = active.copy(startedAtMs = now, watchdogFuture = active.watchdogFuture)
            if (_ttsStatus.value != TtsStatus.DISABLED && _ttsStatus.value != TtsStatus.ERROR) {
                _ttsStatus.value = TtsStatus.SPEAKING
            }
            _diagnostics.value = _diagnostics.value.copy(
                lastWaitToSpeakMs = waitMs,
                lastLifecycleState = "STARTED"
            )
            updateStateSnapshotsLocked()
            shouldNotify = true
        }
        if (shouldNotify) {
            notifyListeners(ListenerNotification(ListenerEventType.STARTED, utteranceId))
        }
    }

    override fun onUtteranceCompleted(utteranceId: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            val active = activeUtterance ?: return
            if (active.entry.event.id != utteranceId) {
                return
            }
            active.watchdogFuture?.cancel(false)
            activeUtterance = null
            _diagnostics.value = _diagnostics.value.copy(
                completedCount = _diagnostics.value.completedCount + 1,
                lastLifecycleState = "COMPLETED"
            )
            notifications.add(ListenerNotification(ListenerEventType.COMPLETED, utteranceId))
            drainNextLocked(notifications)
        }
        dispatchNotifications(notifications)
    }

    override fun onUtteranceInterrupted(utteranceId: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            val active = activeUtterance ?: return
            if (active.entry.event.id != utteranceId) {
                return
            }
            active.watchdogFuture?.cancel(false)
            activeUtterance = null
            _diagnostics.value = _diagnostics.value.copy(
                interruptedCount = _diagnostics.value.interruptedCount + 1,
                lastLifecycleState = "INTERRUPTED"
            )
            notifications.add(ListenerNotification(ListenerEventType.INTERRUPTED, utteranceId))
            drainNextLocked(notifications)
        }
        dispatchNotifications(notifications)
    }

    override fun onUtteranceCancelled(utteranceId: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            val active = activeUtterance ?: return
            if (active.entry.event.id != utteranceId) {
                return
            }
            active.watchdogFuture?.cancel(false)
            activeUtterance = null
            _diagnostics.value = _diagnostics.value.copy(
                cancelledCount = _diagnostics.value.cancelledCount + 1,
                lastLifecycleState = "CANCELLED"
            )
            notifications.add(ListenerNotification(ListenerEventType.CANCELLED, utteranceId))
            drainNextLocked(notifications)
        }
        dispatchNotifications(notifications)
    }

    override fun onUtteranceError(utteranceId: String, errorCode: Int?) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            val active = activeUtterance ?: return
            if (active.entry.event.id != utteranceId) {
                return
            }
            active.watchdogFuture?.cancel(false)
            activeUtterance = null
            incrementErrorCountLocked()
            _diagnostics.value = _diagnostics.value.copy(lastLifecycleState = "ERROR")
            notifications.add(ListenerNotification(ListenerEventType.ERROR, utteranceId, errorCode))
            drainNextLocked(notifications)
        }
        dispatchNotifications(notifications)
    }

    /**
     * Releases the underlying TTS engine and watchdog scheduler.
     */
    fun shutdown() {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            cancelPendingMatchingLocked(predicate = { true }, notifications = notifications)
            activeUtterance?.let {
                it.watchdogFuture?.cancel(false)
                notifications.add(ListenerNotification(ListenerEventType.CANCELLED, it.entry.event.id))
            }
            activeUtterance = null
            _ttsStatus.value = TtsStatus.DISABLED
            speechEngine.shutdown()
            scheduler.shutdownNow()
            updateStateSnapshotsLocked(lifecycleState = "DISABLED")
        }
        dispatchNotifications(notifications)
    }

    private fun startEntryLocked(
        entry: QueuedEntry,
        nowMs: Long,
        notifications: MutableList<ListenerNotification>
    ): Boolean {
        val event = entry.event
        val queueMode = if (event.interruptionPolicy == SpeechInterruptionPolicy.QUEUE) {
            TextToSpeech.QUEUE_ADD
        } else {
            TextToSpeech.QUEUE_FLUSH
        }

        recordDeduplicationLocked(event, nowMs)

        val timeoutMs = watchdogTimeoutMsProvider(event).coerceAtLeast(50L)
        val future = try {
            if (!scheduler.isShutdown) {
                scheduler.schedule(
                    { handleWatchdogTimeout(event.id) },
                    timeoutMs,
                    TimeUnit.MILLISECONDS
                )
            } else null
        } catch (_: Throwable) {
            null
        }

        activeUtterance = ActiveUtterance(
            entry = entry,
            startedAtMs = null,
            watchdogFuture = future
        )
        _ttsStatus.value = TtsStatus.SPEAKING
        updateStateSnapshotsLocked(lastEvent = event, lifecycleState = "DISPATCHED")

        val ok = speechEngine.speak(event.message, queueMode, event.id)
        if (!ok) {
            future?.cancel(false)
            activeUtterance = null
            incrementErrorCountLocked()
            notifications.add(ListenerNotification(ListenerEventType.ERROR, event.id, ERROR_SPEAK_FAILED))
            updateStateSnapshotsLocked(lastEvent = event, lifecycleState = "DISPATCH_FAILED")
            return false
        }

        logSafe(
            "Speak start id=${event.id} source=${event.source} priority=${event.priority} " +
                "mode=${event.mode} queue=${pendingQueue.size}"
        )
        return true
    }

    private fun handleWatchdogTimeout(utteranceId: String) {
        val notifications = mutableListOf<ListenerNotification>()
        synchronized(lock) {
            val active = activeUtterance ?: return
            if (active.entry.event.id != utteranceId) return
            activeUtterance = null
            speechEngine.stop()
            incrementErrorCountLocked()
            _diagnostics.value = _diagnostics.value.copy(lastLifecycleState = "WATCHDOG_TIMEOUT")
            logSafe("Watchdog timeout recovering stuck utterance id=$utteranceId")
            notifications.add(ListenerNotification(ListenerEventType.ERROR, utteranceId, ERROR_CALLBACK_TIMEOUT))
            drainNextLocked(notifications)
        }
        dispatchNotifications(notifications)
    }

    private fun drainNextLocked(notifications: MutableList<ListenerNotification>) {
        if (_ttsStatus.value == TtsStatus.DISABLED ||
            _ttsStatus.value == TtsStatus.ERROR ||
            _ttsStatus.value == TtsStatus.INITIALIZING
        ) {
            updateStateSnapshotsLocked()
            return
        }

        val now = clock()
        purgeExpiredPendingLocked(now, notifications)

        while (pendingQueue.isNotEmpty() && activeUtterance == null) {
            val next = pendingQueue.poll() ?: break
            if (next.event.isExpired(now)) {
                _diagnostics.value = _diagnostics.value.copy(expiredCount = _diagnostics.value.expiredCount + 1)
                notifications.add(ListenerNotification(ListenerEventType.CANCELLED, next.event.id))
                continue
            }
            if (isInactiveModeOrSessionLocked(next.event)) {
                notifications.add(ListenerNotification(ListenerEventType.CANCELLED, next.event.id))
                continue
            }
            if (nonCriticalSuspended && next.event.priority < SpeechPriority.IMMEDIATE_SAFETY) {
                // Keep USER_REQUESTED / HIGH / IMMEDIATE_SAFETY? Drop non-critical while listening; re-insert nothing
                _diagnostics.value = _diagnostics.value.copy(suppressedCount = _diagnostics.value.suppressedCount + 1)
                notifications.add(ListenerNotification(ListenerEventType.CANCELLED, next.event.id))
                continue
            }
            startEntryLocked(next, now, notifications)
        }

        if (activeUtterance == null && (_ttsStatus.value == TtsStatus.SPEAKING || _ttsStatus.value == TtsStatus.READY)) {
            _ttsStatus.value = TtsStatus.READY
            updateStateSnapshotsLocked(lifecycleState = "IDLE")
        } else {
            updateStateSnapshotsLocked()
        }
    }

    private fun shouldPreemptActiveLocked(active: SpeechEvent, incoming: SpeechEvent): Boolean {
        if (active.priority == SpeechPriority.IMMEDIATE_SAFETY) {
            return false
        }
        if (incoming.priority == SpeechPriority.IMMEDIATE_SAFETY) {
            return true
        }
        return when (incoming.interruptionPolicy) {
            SpeechInterruptionPolicy.QUEUE -> false
            SpeechInterruptionPolicy.PREEMPT_LOWER,
            SpeechInterruptionPolicy.FLUSH_NON_CRITICAL -> incoming.priority.rank > active.priority.rank
        }
    }

    private fun preemptActiveLocked(
        current: ActiveUtterance,
        notifications: MutableList<ListenerNotification>
    ) {
        current.watchdogFuture?.cancel(false)
        activeUtterance = null
        speechEngine.stop()
        _diagnostics.value = _diagnostics.value.copy(
            interruptedCount = _diagnostics.value.interruptedCount + 1,
            lastLifecycleState = "PREEMPTED"
        )
        notifications.add(ListenerNotification(ListenerEventType.INTERRUPTED, current.entry.event.id))
        logSafe("Preempted active utterance id=${current.entry.event.id} source=${current.entry.event.source}")
    }

    private fun cancelActiveLocked(
        current: ActiveUtterance,
        notifications: MutableList<ListenerNotification>
    ) {
        current.watchdogFuture?.cancel(false)
        activeUtterance = null
        speechEngine.stop()
        _diagnostics.value = _diagnostics.value.copy(
            cancelledCount = _diagnostics.value.cancelledCount + 1,
            lastLifecycleState = "CANCELLED"
        )
        notifications.add(ListenerNotification(ListenerEventType.CANCELLED, current.entry.event.id))
    }

    private fun flushPendingBelowPriorityLocked(
        minPriorityToKeep: SpeechPriority,
        notifications: MutableList<ListenerNotification>
    ) {
        cancelPendingMatchingLocked(
            predicate = { it.priority.rank < minPriorityToKeep.rank },
            notifications = notifications
        )
    }

    private fun cancelPendingMatchingLocked(
        predicate: (SpeechEvent) -> Boolean,
        notifications: MutableList<ListenerNotification>
    ) {
        if (pendingQueue.isEmpty()) return
        val retained = mutableListOf<QueuedEntry>()
        while (pendingQueue.isNotEmpty()) {
            val entry = pendingQueue.poll() ?: break
            if (predicate(entry.event)) {
                _diagnostics.value = _diagnostics.value.copy(
                    cancelledCount = _diagnostics.value.cancelledCount + 1
                )
                notifications.add(ListenerNotification(ListenerEventType.CANCELLED, entry.event.id))
            } else {
                retained.add(entry)
            }
        }
        pendingQueue.addAll(retained)
    }

    private fun purgeExpiredPendingLocked(
        nowMs: Long,
        notifications: MutableList<ListenerNotification>
    ) {
        if (pendingQueue.isEmpty()) return
        val retained = mutableListOf<QueuedEntry>()
        while (pendingQueue.isNotEmpty()) {
            val entry = pendingQueue.poll() ?: break
            if (entry.event.isExpired(nowMs)) {
                _diagnostics.value = _diagnostics.value.copy(
                    expiredCount = _diagnostics.value.expiredCount + 1
                )
                notifications.add(ListenerNotification(ListenerEventType.CANCELLED, entry.event.id))
            } else {
                retained.add(entry)
            }
        }
        pendingQueue.addAll(retained)
    }

    private fun enqueueWithCapacityLocked(
        entry: QueuedEntry,
        notifications: MutableList<ListenerNotification>
    ): Boolean {
        if (pendingQueue.size < maxPendingQueueSize) {
            pendingQueue.add(entry)
            return true
        }
        // Drop lowest-priority disposable item (preferring oldest) if incoming has higher rank
        val lowest = pendingQueue.maxWithOrNull(
            compareBy<QueuedEntry> { -it.event.priority.rank }.thenBy { -it.sequence }
        )
        if (lowest != null && entry.event.priority.rank > lowest.event.priority.rank) {
            pendingQueue.remove(lowest)
            notifications.add(ListenerNotification(ListenerEventType.CANCELLED, lowest.event.id))
            pendingQueue.add(entry)
            return true
        }
        notifications.add(ListenerNotification(ListenerEventType.CANCELLED, entry.event.id))
        return false
    }

    private fun isInactiveModeOrSessionLocked(event: SpeechEvent): Boolean {
        if (event.priority == SpeechPriority.IMMEDIATE_SAFETY) {
            return false
        }
        val activeMode = currentActiveMode
        if (activeMode != null && event.mode != null && event.mode != activeMode) {
            return true
        }
        val sid = event.sessionId
        if (sid != null && invalidatedSessionIds.contains(sid)) {
            return true
        }
        return false
    }

    private fun isDuplicateLocked(event: SpeechEvent, nowMs: Long): Boolean {
        if (event.isIntentionalRepeat) return false

        val dedupKey = effectiveDeduplicationKey(event) ?: return false

        // Reject if already active or pending with same dedupKey
        if (activeUtterance?.entry?.event?.let { effectiveDeduplicationKey(it) } == dedupKey) {
            return true
        }
        if (pendingQueue.any { effectiveDeduplicationKey(it.event) == dedupKey }) {
            return true
        }

        // Time-window deduplication
        val lastTime = recentDeduplicationTimestamps[dedupKey]
        if (lastTime != null && (nowMs - lastTime) < dedupWindowMs) {
            return true
        }
        return false
    }

    private fun effectiveDeduplicationKey(event: SpeechEvent): String? {
        if (event.deduplicationKey != null) return event.deduplicationKey
        // Preserve requested OCR chunks and voice responses unless exact same key is passed
        if (event.priority == SpeechPriority.USER_REQUESTED || event.source == SpeechSource.OCR) {
            return null
        }
        return "${event.source.name}|${event.message.lowercase()}"
    }

    private fun recordDeduplicationLocked(event: SpeechEvent, nowMs: Long) {
        val dedupKey = effectiveDeduplicationKey(event) ?: return
        recentDeduplicationTimestamps[dedupKey] = nowMs
        // Bound map growth
        if (recentDeduplicationTimestamps.size > MAX_DEDUP_HISTORY) {
            val cutoff = nowMs - dedupWindowMs
            recentDeduplicationTimestamps.entries.removeAll { it.value < cutoff }
        }
    }

    private fun incrementErrorCountLocked() {
        _diagnostics.value = _diagnostics.value.copy(errorCount = _diagnostics.value.errorCount + 1)
    }

    private fun updateStateSnapshotsLocked(
        lastEvent: SpeechEvent? = null,
        lifecycleState: String? = null
    ) {
        val active = activeUtterance?.entry?.event
        _coordinationState.value = SpeechCoordinationState(
            ttsStatus = _ttsStatus.value,
            isSpeaking = active != null,
            activeUtteranceId = active?.id,
            activePriority = active?.priority,
            activeSource = active?.source,
            nonCriticalSpeechSuspended = nonCriticalSuspended,
            safetyInterruptedListening = safetyInterruptedListening,
            pendingQueueSize = pendingQueue.size
        )
        _diagnostics.value = _diagnostics.value.copy(
            queuedCount = pendingQueue.size,
            lastEventSource = lastEvent?.source ?: _diagnostics.value.lastEventSource,
            lastEventPriority = lastEvent?.priority ?: _diagnostics.value.lastEventPriority,
            lastLifecycleState = lifecycleState ?: _diagnostics.value.lastLifecycleState
        )
    }

    private fun dispatchNotifications(notifications: List<ListenerNotification>) {
        for (n in notifications) {
            notifyListeners(n)
        }
    }

    private fun notifyListeners(n: ListenerNotification) {
        for (listener in utteranceListeners) {
            try {
                when (n.type) {
                    ListenerEventType.STARTED -> listener.onUtteranceStarted(n.utteranceId)
                    ListenerEventType.COMPLETED -> listener.onUtteranceCompleted(n.utteranceId)
                    ListenerEventType.INTERRUPTED -> listener.onUtteranceInterrupted(n.utteranceId)
                    ListenerEventType.CANCELLED -> listener.onUtteranceCancelled(n.utteranceId)
                    ListenerEventType.ERROR -> listener.onUtteranceError(n.utteranceId, n.errorCode)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error in SpeechUtteranceListener (${n.type})", t)
            }
        }
    }

    private fun logSafe(msg: String) {
        Log.d(TAG, msg)
    }

    companion object {
        private const val TAG = "DefaultSpeechController"
        const val DEFAULT_DEDUP_WINDOW_MS = 1500L
        const val DEFAULT_MAX_QUEUE_SIZE = 12
        const val MAX_DEDUP_HISTORY = 64
        const val MIN_WATCHDOG_TIMEOUT_MS = 8000L
        const val PER_CHAR_WATCHDOG_MS = 150L

        const val ERROR_TTS_UNAVAILABLE = -1001
        const val ERROR_SPEAK_FAILED = -1002
        const val ERROR_CALLBACK_TIMEOUT = -1003

        fun defaultWatchdogScheduler(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "VisionEye-SpeechWatchdog").apply { isDaemon = true }
            }
    }
}
