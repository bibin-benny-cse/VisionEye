package com.bibin.visioneye.ai

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.bibin.visioneye.camera.CommonFrameAnalyzer
import com.bibin.visioneye.camera.FrameAnalyzer
import com.bibin.visioneye.camera.GenerationAwareFrameAnalyzer
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraXFrameAdapter
import com.bibin.visioneye.camera.frame.FrameProcessingTimings
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.fusion.decision.DecisionDiagnostics
import com.bibin.visioneye.fusion.decision.DecisionEngine
import com.bibin.visioneye.fusion.decision.DefaultDecisionEngine
import com.bibin.visioneye.fusion.decision.PerceptionContext
import com.bibin.visioneye.speech.SpeechEventArbitrator
import com.bibin.visioneye.speech.DefaultSpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.toSpeechPriority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Diagnostic and development output state for YOLO object detection and alert selection.
 *
 * Clearly demarcated as development information to verify model inference,
 * schema validation, and frame delivery during testing.
 *
 * @property isReady True if model is loaded and ready to process incoming frames.
 * @property statusCode Distinct diagnostic status identifier.
 * @property statusMessage Clean, non-technical status summary suitable for UI display.
 * @property diagnosticDetails Optional detailed diagnostic or recovery information for developers.
 * @property inferenceTimeMs Latency in milliseconds for the most recent frame analysis.
 * @property detections Immutable list of detected objects with normalized bounding boxes.
 * @property lastInferenceTimestamp Epoch timestamp when the last frame was processed.
 * @property selectedAlerts Context-aware prioritized alerts chosen by the [DecisionEngine].
 * @property suppressedAlertCount Count of detections suppressed by cooldown or capacity limit.
 * @property primaryAlert The top-ranked active alert candidate, if any.
 * @property alertStatus High-level alert status indicator ("ACTIVE", "COOLDOWN", "IDLE").
 * @property ttsStatus Current TextToSpeech status string.
 * @property ttsQueuedCount Number of pending alerts in the speech arbitrator queue.
 * @property ttsActiveMessage Message currently being spoken by TTS, if any.
 * @property analysisGeneration Active monotonically increasing inference activation generation.
 * @property consecutiveErrors Count of consecutive inference errors recorded in the current generation.
 * @property lastValidInferenceElapsedMs Monotonic elapsed timestamp when the latest valid inference committed.
 */
data class YoloDebugState(
    val isReady: Boolean = false,
    val statusCode: DetectorStatusCode = DetectorStatusCode.INITIALIZING,
    val statusMessage: String = "INITIALIZING",
    val diagnosticDetails: String? = null,
    val inferenceTimeMs: Long = 0L,
    val detections: List<Detection> = emptyList(),
    val lastInferenceTimestamp: Long = 0L,
    val selectedAlerts: List<AlertCandidate> = emptyList(),
    val suppressedAlertCount: Int = 0,
    val primaryAlert: AlertCandidate? = selectedAlerts.firstOrNull(),
    val alertStatus: String = if (selectedAlerts.isNotEmpty()) "ACTIVE" else if (detections.isNotEmpty()) "COOLDOWN" else "IDLE",
    val ttsStatus: String = "IDLE",
    val newAlertEvent: AlertCandidate? = null,
    val ttsQueuedCount: Int = 0,
    val ttsActiveMessage: String? = null,
    val analysisGeneration: Long = 0L,
    val consecutiveErrors: Int = 0,
    val lastValidInferenceElapsedMs: Long = 0L,
    val activeHazards: List<AlertCandidate> = selectedAlerts,
    val decisionDiagnostics: DecisionDiagnostics = DecisionDiagnostics()
)

/**
 * Connects the CameraX and Direct UVC frame analysis pipelines to [ObjectDetector] and [DecisionEngine].
 *
 * Implements [FrameAnalyzer], [CommonFrameAnalyzer], and [GenerationAwareFrameAnalyzer] to consume
 * scheduled frames offloaded to a background thread while enforcing strict generation-based
 * invalidation so stale conversions, detections, tracking updates, errors, or obstacle speech can
 * never leak across detection disable/re-enable, mode switches, or camera source changes.
 *
 * ## Lock Ordering
 * 1. `LatestFrameAnalysisRunner.lock` (never invokes analyzer inside lock)
 * 2. `YoloV8Detector.inferenceLock` (never acquires [commitLock])
 * 3. `YoloFrameAnalyzer.commitLock` (short atomic result-commit boundary only)
 * 4. `DefaultDecisionEngine.lock`
 * 5. `DefaultSpeechEventArbitrator.lock` (released before speech controller stop calls)
 *
 * Image conversion and TensorFlow Lite inference execute strictly outside [commitLock].
 */
class YoloFrameAnalyzer(
    private val detector: ObjectDetector,
    val decisionEngine: DecisionEngine = DefaultDecisionEngine(),
    val speechController: SpeechController? = null,
    val speechEventArbitrator: SpeechEventArbitrator? = speechController?.let { DefaultSpeechEventArbitrator(it) },
    private val elapsedTimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallTimeProvider: () -> Long = { System.currentTimeMillis() }
) : FrameAnalyzer, CommonFrameAnalyzer, GenerationAwareFrameAnalyzer {

    private val transitionLock = Any()
    private val commitLock = Any()
    private val analysisGeneration = AtomicLong(1L)
    private val generationActive = AtomicBoolean(true)
    private var lastFrameRotationDegrees: Int? = null
    private val _yoloState = MutableStateFlow(YoloDebugState(analysisGeneration = 1L))
    val yoloState: StateFlow<YoloDebugState> = _yoloState.asStateFlow()

    @Volatile
    var onEvaluationUpdated: (() -> Unit)? = null

    init {
        // Initialize detector and align speech arbitrator generation from the very first frame.
        val success = detector.initialize()
        speechEventArbitrator?.invalidateGeneration(
            newGeneration = analysisGeneration.get(),
            stopActiveSpeech = false
        )
        updateStatusFromDetectorState(success)
    }

    /** Returns the current monotonically increasing analysis generation. */
    fun currentGeneration(): Long = analysisGeneration.get()

    /** Returns true if the current analysis generation is active and allowed to publish results. */
    fun isGenerationActive(): Boolean = generationActive.get()

    override fun analyze(imageProxy: ImageProxy) {
        val capturedGeneration = analysisGeneration.get()
        val adapter = CameraXFrameAdapter(
            imageProxy = imageProxy,
            closeProxyOnRelease = false
        )
        try {
            analyzeFrameWithGeneration(adapter, capturedGeneration)
        } finally {
            adapter.release()
        }
    }

    override fun analyzeFrame(frame: CameraFrame) {
        analyzeFrameWithGeneration(frame, analysisGeneration.get())
    }

    override fun analyzeFrameWithGeneration(
        frame: CameraFrame,
        capturedGeneration: Long
    ): FrameProcessingTimings = analyzeFrame(frame, capturedGeneration) { true }

    /**
     * Source-independent shared YOLO execution entry point used by both CameraX and Direct UVC.
     *
     * Performs pixel conversion and TensorFlow Lite inference outside [commitLock], then enters a
     * short atomic [commitLock] boundary that validates [capturedGeneration], [generationActive],
     * and [shouldPublishResult] before updating tracking, obstacle speech, and debug state.
     */
    fun analyzeFrame(
        frame: CameraFrame,
        capturedGeneration: Long = analysisGeneration.get(),
        shouldPublishResult: () -> Boolean
    ): FrameProcessingTimings {
        if (!isGenerationValid(capturedGeneration, shouldPublishResult)) {
            return FrameProcessingTimings(published = false)
        }

        val initialDetectorState = detector.state.value
        if (initialDetectorState !is DetectorState.Ready) {
            synchronized(commitLock) {
                if (isGenerationValid(capturedGeneration, shouldPublishResult)) {
                    val prevErrors = _yoloState.value.consecutiveErrors
                    val nextErrors = if (initialDetectorState is DetectorState.InferenceError) {
                        prevErrors + 1
                    } else {
                        prevErrors
                    }
                    _yoloState.value = YoloDebugState(
                        isReady = false,
                        statusCode = initialDetectorState.statusCode,
                        statusMessage = initialDetectorState.userStatusMessage,
                        diagnosticDetails = initialDetectorState.diagnosticDetails,
                        analysisGeneration = capturedGeneration,
                        consecutiveErrors = nextErrors,
                        lastValidInferenceElapsedMs = _yoloState.value.lastValidInferenceElapsedMs
                    )
                }
            }
            return FrameProcessingTimings(
                published = false,
                errorMessage = initialDetectorState.diagnosticDetails ?: initialDetectorState.userStatusMessage
            )
        }

        val totalStart = SystemClock.uptimeMillis()
        try {
            val rotationDegrees = frame.metadata.rotationDegrees
            val conversionStart = SystemClock.uptimeMillis()
            val bitmap = frame.toBitmap()
            val conversionDurationMs = (SystemClock.uptimeMillis() - conversionStart).coerceAtLeast(0L)

            if (!isGenerationValid(capturedGeneration, shouldPublishResult)) {
                return FrameProcessingTimings(
                    published = false,
                    conversionDurationMs = conversionDurationMs
                )
            }

            val inferenceStart = SystemClock.uptimeMillis()
            val detections = detector.detect(bitmap, rotationDegrees)
            val inferenceDurationMs = (SystemClock.uptimeMillis() - inferenceStart).coerceAtLeast(0L)
            val totalDurationMs = (SystemClock.uptimeMillis() - totalStart).coerceAtLeast(0L)

            val result = synchronized(commitLock) {
                if (!isGenerationValid(capturedGeneration, shouldPublishResult)) {
                    return FrameProcessingTimings(
                        published = false,
                        conversionDurationMs = conversionDurationMs,
                        inferenceDurationMs = inferenceDurationMs,
                        totalProcessingDurationMs = totalDurationMs
                    )
                }

                val currentDetectorState = detector.state.value
                if (currentDetectorState is DetectorState.InferenceError) {
                    val nextErrors = _yoloState.value.consecutiveErrors + 1
                    _yoloState.value = YoloDebugState(
                        isReady = false,
                        statusCode = DetectorStatusCode.INFERENCE_ERROR,
                        statusMessage = currentDetectorState.userStatusMessage,
                        diagnosticDetails = currentDetectorState.diagnosticDetails,
                        inferenceTimeMs = totalDurationMs,
                        analysisGeneration = capturedGeneration,
                        consecutiveErrors = nextErrors,
                        lastValidInferenceElapsedMs = _yoloState.value.lastValidInferenceElapsedMs
                    )
                    FrameProcessingTimings(
                        published = false,
                        conversionDurationMs = conversionDurationMs,
                        inferenceDurationMs = inferenceDurationMs,
                        totalProcessingDurationMs = totalDurationMs,
                        errorMessage = currentDetectorState.diagnosticDetails
                    )
                } else {
                    val wallNowMs = wallTimeProvider()
                    val elapsedNowMs = elapsedTimeProvider()

                    // Reset tracker cleanly if camera rotation / coordinate system changed mid-session
                    val prevRotation = lastFrameRotationDegrees
                    if (prevRotation != null && prevRotation != rotationDegrees) {
                        decisionEngine.onCoordinateSystemChanged()
                        speechEventArbitrator?.resetSessionSpeechState(stopActiveSpeech = false)
                    }
                    lastFrameRotationDegrees = rotationDegrees

                    // Execute rule-based context-aware decision engine with temporal stabilization
                    val decisionResult = if (decisionEngine is DefaultDecisionEngine) {
                        decisionEngine.process(
                            detections = detections,
                            timestampMs = wallNowMs,
                            elapsedNowMs = elapsedNowMs,
                            perceptionContext = PerceptionContext()
                        )
                    } else {
                        decisionEngine.process(
                            detections = detections,
                            timestampMs = wallNowMs
                        )
                    }

                    // Notify speech arbitrator of expired tracks so reappearing objects remain announceable
                    if (decisionResult.expiredTracks.isNotEmpty()) {
                        speechEventArbitrator?.onTracksExpired(decisionResult.expiredTracks)
                    }

                    // Authoritative Single-Channel Speech Arbitrator scoped to capturedGeneration
                    if (speechEventArbitrator != null) {
                        val alertsToSubmit = if (decisionResult.newAlertEvents.isNotEmpty()) {
                            decisionResult.newAlertEvents
                        } else if (decisionResult.newAlertEvent != null) {
                            listOf(decisionResult.newAlertEvent)
                        } else {
                            emptyList()
                        }
                        speechEventArbitrator.submitForGeneration(alertsToSubmit, capturedGeneration)
                    } else {
                        decisionResult.newAlertEvent?.let { newAlert ->
                            speechController?.submit(
                                SpeechEvent(
                                    message = newAlert.message,
                                    source = SpeechSource.OBSTACLE,
                                    priority = newAlert.priority.toSpeechPriority(),
                                    mode = VisionMode.NAVIGATE,
                                    deduplicationKey = newAlert.deduplicationKey,
                                    sessionId = "obstacle_gen_$capturedGeneration",
                                    isIntentionalRepeat = newAlert.isEscalation
                                )
                            )
                        }
                    }

                    val arbitratorQueued = speechEventArbitrator?.queuedCount ?: 0
                    val arbitratorSpeaking = speechEventArbitrator?.isSpeaking ?: false
                    val arbitratorActiveMsg = speechEventArbitrator?.activeAlert?.message

                    val currentTtsStatus = when {
                        arbitratorQueued > 0 -> "QUEUED ($arbitratorQueued)"
                        arbitratorSpeaking -> "SPEAKING"
                        decisionResult.newAlertEvent != null -> "SPOKEN"
                        else -> "IDLE"
                    }

                    _yoloState.value = YoloDebugState(
                        isReady = true,
                        statusCode = DetectorStatusCode.MODEL_READY,
                        statusMessage = "READY",
                        diagnosticDetails = null,
                        inferenceTimeMs = totalDurationMs,
                        detections = detections,
                        lastInferenceTimestamp = wallNowMs,
                        selectedAlerts = decisionResult.selectedAlerts,
                        suppressedAlertCount = decisionResult.suppressedCount,
                        primaryAlert = decisionResult.activeHazards.firstOrNull() ?: decisionResult.selectedAlerts.firstOrNull(),
                        newAlertEvent = decisionResult.newAlertEvent,
                        ttsStatus = currentTtsStatus,
                        ttsQueuedCount = arbitratorQueued,
                        ttsActiveMessage = arbitratorActiveMsg,
                        analysisGeneration = capturedGeneration,
                        consecutiveErrors = 0,
                        lastValidInferenceElapsedMs = elapsedNowMs,
                        activeHazards = decisionResult.activeHazards,
                        decisionDiagnostics = decisionResult.diagnostics
                    )
                    FrameProcessingTimings(
                        published = true,
                        conversionDurationMs = conversionDurationMs,
                        inferenceDurationMs = inferenceDurationMs,
                        totalProcessingDurationMs = totalDurationMs
                    )
                }
            }
            onEvaluationUpdated?.invoke()
            return result
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing YOLO frame analysis", t)
            val errMsg = t.localizedMessage ?: "Unknown analysis failure"
            var publishedError = false
            synchronized(commitLock) {
                if (isGenerationValid(capturedGeneration, shouldPublishResult)) {
                    _yoloState.value = _yoloState.value.copy(
                        isReady = false,
                        statusCode = DetectorStatusCode.INFERENCE_ERROR,
                        statusMessage = "INFERENCE ERROR",
                        diagnosticDetails = errMsg,
                        detections = emptyList(),
                        selectedAlerts = emptyList(),
                        activeHazards = emptyList(),
                        primaryAlert = null,
                        newAlertEvent = null,
                        decisionDiagnostics = DecisionDiagnostics(),
                        analysisGeneration = capturedGeneration,
                        consecutiveErrors = _yoloState.value.consecutiveErrors + 1
                    )
                    publishedError = true
                }
            }
            if (publishedError) {
                onEvaluationUpdated?.invoke()
            }
            return FrameProcessingTimings(
                published = false,
                totalProcessingDurationMs = (SystemClock.uptimeMillis() - totalStart).coerceAtLeast(0L),
                errorMessage = errMsg
            )
        }
    }

    private fun isGenerationValid(
        capturedGeneration: Long,
        shouldPublishResult: () -> Boolean
    ): Boolean {
        return generationActive.get() &&
            analysisGeneration.get() == capturedGeneration &&
            shouldPublishResult()
    }

    private fun updateStatusFromDetectorState(initSuccess: Boolean) {
        val state = detector.state.value
        val gen = analysisGeneration.get()
        _yoloState.value = YoloDebugState(
            isReady = state is DetectorState.Ready,
            statusCode = state.statusCode,
            statusMessage = state.userStatusMessage,
            diagnosticDetails = state.diagnosticDetails,
            analysisGeneration = gen
        )
    }

    /**
     * Advances the analysis generation, clears pending detections and tracking history,
     * resets the obstacle speech queue for obsolete generations, and sets whether the
     * newly minted generation accepts results ([reEnable]).
     */
    fun invalidateGeneration(reEnable: Boolean, reason: String? = null): Long {
        val newGeneration: Long
        synchronized(transitionLock) {
            // 1. Advance generation while holding publication inactive until obsolete speech is cancelled
            synchronized(commitLock) {
                newGeneration = analysisGeneration.incrementAndGet()
                generationActive.set(false)
                lastFrameRotationDegrees = null
                decisionEngine.resetCooldowns()
                val state = detector.state.value
                _yoloState.value = YoloDebugState(
                    isReady = state is DetectorState.Ready,
                    statusCode = state.statusCode,
                    statusMessage = state.userStatusMessage,
                    diagnosticDetails = reason ?: state.diagnosticDetails,
                    ttsStatus = "IDLE",
                    ttsQueuedCount = 0,
                    ttsActiveMessage = null,
                    analysisGeneration = newGeneration,
                    consecutiveErrors = 0,
                    lastValidInferenceElapsedMs = 0L
                )
            }
            // 2. Cancel obsolete obstacle speech outside commitLock, preserving only newGeneration
            val preservedSessionId = "obstacle_gen_$newGeneration"
            if (speechEventArbitrator != null) {
                speechEventArbitrator.invalidateGeneration(newGeneration, stopActiveSpeech = true)
            } else {
                speechController?.stopForSourceExcludingSession(SpeechSource.OBSTACLE, preservedSessionId)
            }
            // 3. Only activate publication after obsolete speech cancellation finishes
            if (reEnable) {
                synchronized(commitLock) {
                    if (analysisGeneration.get() == newGeneration) {
                        generationActive.set(true)
                    }
                }
            }
        }
        onEvaluationUpdated?.invoke()
        return newGeneration
    }

    /**
     * Clears obsolete detections, hazards, and pending obstacle speech when perception
     * becomes stale without disrupting camera/health stale-age timestamps.
     */
    fun clearObsoleteHazards(reason: String? = null) {
        synchronized(transitionLock) {
            synchronized(commitLock) {
                decisionEngine.resetCooldowns()
                val cur = _yoloState.value
                _yoloState.value = cur.copy(
                    diagnosticDetails = reason ?: cur.diagnosticDetails,
                    detections = emptyList(),
                    selectedAlerts = emptyList(),
                    activeHazards = emptyList(),
                    primaryAlert = null,
                    newAlertEvent = null,
                    suppressedAlertCount = 0,
                    ttsStatus = "IDLE",
                    ttsQueuedCount = 0,
                    ttsActiveMessage = null,
                    decisionDiagnostics = DecisionDiagnostics()
                )
            }
            if (speechEventArbitrator != null) {
                speechEventArbitrator.resetSessionSpeechState(stopActiveSpeech = true)
            } else {
                speechController?.stopForSource(SpeechSource.OBSTACLE)
            }
        }
    }

    /**
     * Resets detection output state without unintentionally re-enabling a paused/disabled session.
     */
    fun reset() {
        invalidateGeneration(reEnable = generationActive.get())
    }

    companion object {
        private const val TAG = "YoloFrameAnalyzer"
    }
}

