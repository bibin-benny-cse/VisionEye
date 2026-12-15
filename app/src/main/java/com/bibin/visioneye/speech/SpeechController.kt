package com.bibin.visioneye.speech

import com.bibin.visioneye.core.mode.VisionMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Priority levels for spoken audio feedback ordered from lowest to highest precedence:
 * 1. [BACKGROUND_INFO] — Nonessential environmental information
 * 2. [NORMAL] — Mode and command feedback
 * 3. [USER_REQUESTED] — User-requested content (e.g. OCR reading, repeat commands)
 * 4. [HIGH] — High-priority navigation maneuvers and safety cues
 * 5. [IMMEDIATE_SAFETY] — Immediate safety warnings and urgent SOS feedback
 */
enum class SpeechPriority(val rank: Int) {
    BACKGROUND_INFO(1),
    NORMAL(2),
    USER_REQUESTED(3),
    HIGH(4),
    IMMEDIATE_SAFETY(5)
}

/**
 * Listener interface for Text-To-Speech utterance playback lifecycle events.
 */
interface SpeechUtteranceListener {
    /**
     * Called when an utterance begins audio playback.
     */
    fun onUtteranceStarted(utteranceId: String) {}

    /**
     * Called when an utterance completes audio playback successfully.
     */
    fun onUtteranceCompleted(utteranceId: String) {}

    /**
     * Called when an active utterance is preempted by higher-priority speech.
     */
    fun onUtteranceInterrupted(utteranceId: String) {}

    /**
     * Called when an utterance is cancelled (e.g. mode change or explicit stop) before completion.
     */
    fun onUtteranceCancelled(utteranceId: String) {}

    /**
     * Called when an utterance playback encounters an error or fails to start.
     */
    fun onUtteranceError(utteranceId: String, errorCode: Int? = null) {}
}

/**
 * Architectural contract for centralized Text-To-Speech (TTS) and voice feedback.
 */
interface SpeechController {
    /**
     * Observable speech & voice coordination state.
     */
    val coordinationState: StateFlow<SpeechCoordinationState>
        get() = MutableStateFlow(SpeechCoordinationState())

    /**
     * Submits a structured [SpeechEvent] through the centralized priority arbitrator.
     */
    fun submit(event: SpeechEvent): SpeechSubmissionResult {
        speak(event.message, event.priority, event.id)
        return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY)
    }

    /**
     * Speaks the given [utterance] with specified [priority].
     */
    fun speak(utterance: String, priority: SpeechPriority = SpeechPriority.NORMAL)

    /**
     * Speaks the given [utterance] with specified [priority] and custom [utteranceId].
     */
    fun speak(utterance: String, priority: SpeechPriority, utteranceId: String) {
        speak(utterance, priority)
    }

    /**
     * Stops non-critical active and pending speech while preserving [SpeechPriority.IMMEDIATE_SAFETY].
     */
    fun stop()

    /**
     * Stops active/pending speech belonging to [mode] while preserving unrelated critical
     * and [SpeechPriority.IMMEDIATE_SAFETY] announcements.
     */
    fun stopForMode(mode: VisionMode) {
        stop()
    }

    /**
     * Stops active/pending speech belonging to [source] while preserving unrelated critical
     * and [SpeechPriority.IMMEDIATE_SAFETY] announcements (unless [source] is [SpeechSource.SOS]).
     */
    fun stopForSource(source: SpeechSource) {
        stop()
    }

    /**
     * Suspends non-critical speech output (e.g. while microphone voice recognition is active).
     */
    fun suspendNonCriticalSpeech(reason: String = "voice_listening") {}

    /**
     * Resumes non-critical speech output after voice listening ends.
     */
    fun resumeNonCriticalSpeech() {}

    /**
     * Notifies the speech controller whether voice input listening is currently active so
     * immediate-safety interruptions can be surfaced via [coordinationState].
     */
    fun notifyListeningActive(active: Boolean) {}

    /**
     * Clears the safety-interruption flag once the voice controller has handled it.
     */
    fun acknowledgeSafetyInterruption() {}

    /**
     * Announces mode transition to the visually impaired user using the mode's configured introduction.
     */
    fun announceMode(mode: VisionMode) {
        val priority = if (mode == VisionMode.SOS) {
            SpeechPriority.IMMEDIATE_SAFETY
        } else {
            SpeechPriority.NORMAL
        }
        submit(
            SpeechEvent(
                message = mode.announcement,
                source = SpeechSource.MODE,
                priority = priority,
                mode = mode,
                interruptionPolicy = if (mode == VisionMode.SOS) {
                    SpeechInterruptionPolicy.FLUSH_NON_CRITICAL
                } else {
                    SpeechInterruptionPolicy.PREEMPT_LOWER
                }
            )
        )
    }

    /**
     * Announces mode transition to the visually impaired user.
     */
    fun announceMode(modeName: String) {
        submit(
            SpeechEvent(
                message = modeName,
                source = SpeechSource.MODE,
                priority = SpeechPriority.NORMAL
            )
        )
    }

    /**
     * Registers an utterance playback lifecycle listener.
     */
    fun addUtteranceListener(listener: SpeechUtteranceListener) {}

    /**
     * Unregisters an utterance playback lifecycle listener.
     */
    fun removeUtteranceListener(listener: SpeechUtteranceListener) {}

    /**
     * Returns the current timestamp on the clock used by this speech controller
     * so TTL calculations stay synchronized with callers using monotonic uptime clocks.
     */
    fun currentClockMs(): Long = System.currentTimeMillis()

    /**
     * Returns the active speech session identifier for [mode], if tracked.
     */
    fun currentSessionId(mode: VisionMode): String? = null

    /**
     * Invalidates a specific speech [sessionId] (e.g., on camera stop/failure within the same mode)
     * and drops pending non-critical utterances tagged with it.
     */
    fun invalidateSession(sessionId: String) {}
}
