package com.bibin.visioneye.speech

import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.AlertPriority
import java.util.concurrent.atomic.AtomicLong

/**
 * Identifies the subsystem originating a [SpeechEvent].
 */
enum class SpeechSource {
    OBSTACLE,
    OCR,
    CURRENCY,
    PEOPLE,
    NAVIGATION,
    SOS,
    VOICE,
    MODE,
    SYSTEM
}

/**
 * Explicit policy controlling whether an incoming [SpeechEvent] queues behind
 * or interrupts lower-priority active speech.
 *
 * Note: No policy other than [SpeechPriority.IMMEDIATE_SAFETY] may interrupt
 * active [SpeechPriority.IMMEDIATE_SAFETY] speech.
 */
enum class SpeechInterruptionPolicy {
    /** Enqueue behind active speech according to priority order. */
    QUEUE,

    /** Interrupt active speech only if active speech has strictly lower priority. */
    PREEMPT_LOWER,

    /**
     * Interrupt active non-critical speech and clear non-critical pending queue items
     * so urgent feedback is heard immediately.
     */
    FLUSH_NON_CRITICAL;

    companion object {
        fun defaultFor(priority: SpeechPriority): SpeechInterruptionPolicy = when (priority) {
            SpeechPriority.IMMEDIATE_SAFETY -> FLUSH_NON_CRITICAL
            SpeechPriority.URGENT_OBSTACLE,
            SpeechPriority.HIGH -> PREEMPT_LOWER
            SpeechPriority.USER_REQUESTED,
            SpeechPriority.NORMAL,
            SpeechPriority.BACKGROUND_INFO -> QUEUE
        }
    }
}

/**
 * Thread-safe unique identifier generator for speech utterances and sessions.
 */
object SpeechIdGenerator {
    private val utteranceSequence = AtomicLong(0L)
    private val sessionSequence = AtomicLong(0L)

    fun nextUtteranceId(prefix: String = "visioneye_utt"): String {
        return "${prefix}_${utteranceSequence.incrementAndGet()}"
    }

    fun nextSessionId(mode: VisionMode): String {
        return "session_${mode.name}_${sessionSequence.incrementAndGet()}"
    }
}

/**
 * Unified speech event contract used across VisionEye subsystems.
 *
 * Interrupted utterances are explicitly discarded and notified via
 * [SpeechUtteranceListener.onUtteranceInterrupted] unless the caller re-requests them.
 */
data class SpeechEvent(
    val id: String = SpeechIdGenerator.nextUtteranceId(),
    val message: String,
    val source: SpeechSource = SpeechSource.SYSTEM,
    val priority: SpeechPriority = SpeechPriority.NORMAL,
    val createdAtMs: Long = System.currentTimeMillis(),
    val ttlMs: Long? = null,
    val deduplicationKey: String? = null,
    val interruptionPolicy: SpeechInterruptionPolicy = SpeechInterruptionPolicy.defaultFor(priority),
    val mode: VisionMode? = null,
    val sessionId: String? = null,
    val isIntentionalRepeat: Boolean = false
) {
    val expiresAtMs: Long?
        get() = ttlMs?.let { createdAtMs + it }

    fun isExpired(nowMs: Long): Boolean {
        val expiry = expiresAtMs ?: return false
        return nowMs > expiry
    }
}

/**
 * Outcome of submitting a [SpeechEvent] to [SpeechController].
 */
enum class SpeechSubmissionStatus {
    SPOKEN_IMMEDIATELY,
    QUEUED_FOR_INIT,
    QUEUED,
    PREEMPTED_ACTIVE,
    SUPPRESSED_DUPLICATE,
    SUPPRESSED_LISTENING,
    REJECTED_EXPIRED,
    REJECTED_INACTIVE_MODE,
    REJECTED_INVALID,
    ENGINE_UNAVAILABLE
}

data class SpeechSubmissionResult(
    val eventId: String,
    val status: SpeechSubmissionStatus
) {
    val accepted: Boolean
        get() = status == SpeechSubmissionStatus.SPOKEN_IMMEDIATELY ||
            status == SpeechSubmissionStatus.QUEUED_FOR_INIT ||
            status == SpeechSubmissionStatus.QUEUED ||
            status == SpeechSubmissionStatus.PREEMPTED_ACTIVE
}

/**
 * Observable coordination state consumed by voice recognition and UI diagnostics.
 */
data class SpeechCoordinationState(
    val ttsStatus: TtsStatus = TtsStatus.UNINITIALIZED,
    val isSpeaking: Boolean = false,
    val activeUtteranceId: String? = null,
    val activePriority: SpeechPriority? = null,
    val activeSource: SpeechSource? = null,
    val nonCriticalSpeechSuspended: Boolean = false,
    val safetyInterruptedListening: Boolean = false,
    val pendingQueueSize: Int = 0
)

/**
 * Privacy-safe diagnostic counters for speech output observability.
 */
data class SpeechDiagnostics(
    val acceptedCount: Long = 0L,
    val queuedCount: Int = 0,
    val suppressedCount: Long = 0L,
    val expiredCount: Long = 0L,
    val interruptedCount: Long = 0L,
    val cancelledCount: Long = 0L,
    val errorCount: Long = 0L,
    val completedCount: Long = 0L,
    val lastWaitToSpeakMs: Long? = null,
    val lastEventSource: SpeechSource? = null,
    val lastEventPriority: SpeechPriority? = null,
    val lastLifecycleState: String = "UNINITIALIZED"
)

/**
 * Maps obstacle/fusion [AlertPriority] ranks into unified [SpeechPriority] tiers.
 */
fun AlertPriority.toSpeechPriority(): SpeechPriority = when (this) {
    AlertPriority.COLLISION_WARNING -> SpeechPriority.IMMEDIATE_SAFETY
    AlertPriority.IMMEDIATE_OBSTACLE,
    AlertPriority.URGENT -> SpeechPriority.URGENT_OBSTACLE
    AlertPriority.HIGH -> SpeechPriority.HIGH
    AlertPriority.NAVIGATION_INSTRUCTION,
    AlertPriority.MEDIUM -> SpeechPriority.NORMAL
    AlertPriority.GENERAL_OBJECT_INFO,
    AlertPriority.LOW -> SpeechPriority.BACKGROUND_INFO
}
