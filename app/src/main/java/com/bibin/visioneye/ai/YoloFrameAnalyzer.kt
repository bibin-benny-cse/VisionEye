package com.bibin.visioneye.ai

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.bibin.visioneye.ai.benchmark.DetectorRuntimeMetadata
import com.bibin.visioneye.ai.benchmark.FrameFreshnessMetrics
import com.bibin.visioneye.ai.benchmark.InferenceStageTimings
import com.bibin.visioneye.ai.benchmark.LiveInferenceSample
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
import com.bibin.visioneye.speech.WarningDeliveryOutcome
import com.bibin.visioneye.speech.toSpeechPriority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
    private val wallTimeProvider: () -> Long = { System.currentTimeMillis() },
    private val nanoTimeProvider: () -> Long = { System.nanoTime() }
) : FrameAnalyzer, CommonFrameAnalyzer, GenerationAwareFrameAnalyzer {

    private val transitionLock = Any()
    private val commitLock = Any()
    private val liveAnalysisGateLock = ReentrantLock()
    private val liveAnalysisDrainedCondition = liveAnalysisGateLock.newCondition()
    private val analysisGeneration = AtomicLong(1L)
    private val generationActive = AtomicBoolean(true)
    @Volatile
    private var exclusiveControlledBenchmarkActive: Boolean = false
    @Volatile
    private var experimentalBackendSession: ExperimentalInferenceSession? = null
    private var inFlightLiveAnalysisCount: Int = 0
    private var lastFrameRotationDegrees: Int? = null
    private val _yoloState = MutableStateFlow(YoloDebugState(analysisGeneration = 1L))
    val yoloState: StateFlow<YoloDebugState> = _yoloState.asStateFlow()

    @Volatile
    var onEvaluationUpdated: (() -> Unit)? = null

    @Volatile
    var onBenchmarkSample: ((LiveInferenceSample) -> Unit)? = null

    val detectorRuntimeMetadata: DetectorRuntimeMetadata
        get() = detector.runtimeMetadata()

    fun currentDetectorThreadCount(): Int = detector.activeThreadCount()

    fun reconfigureDetectorThreads(numThreads: Int): Boolean = detector.reconfigureThreadCount(numThreads)

    fun runControlledInferenceIteration(
        bitmap: Bitmap,
        orientationDegrees: Int = 0,
        strategy: TensorPackingStrategy = TensorPackingStrategy.OPTIMIZED_BULK
    ): DetectorTimedResult =
        detector.detectWithTensorStrategy(bitmap, orientationDegrees, strategy)

    fun compareTensorPreparation(
        bitmap: Bitmap,
        orientationDegrees: Int = 0
    ): TensorEquivalenceResult? =
        detector.compareTensorPreparationStrategies(bitmap, orientationDegrees)

    /**
     * Prevents live camera frames from entering [detector] while a controlled benchmark
     * reconfigures interpreter threads or executes offline/A-B iterations, and waits for
     * any single in-flight live inference pass to finish before returning.
     */
    fun beginExclusiveDetectorBenchmark(timeoutMs: Long = 5_000L): Boolean {
        return liveAnalysisGateLock.withLock {
            exclusiveControlledBenchmarkActive = true
            var remainingNs = timeoutMs.coerceAtLeast(0L) * 1_000_000L
            while (inFlightLiveAnalysisCount > 0) {
                if (remainingNs <= 0L) {
                    exclusiveControlledBenchmarkActive = false
                    liveAnalysisDrainedCondition.signalAll()
                    return@withLock false
                }
                try {
                    remainingNs = liveAnalysisDrainedCondition.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    exclusiveControlledBenchmarkActive = false
                    liveAnalysisDrainedCondition.signalAll()
                    return@withLock false
                }
            }
            true
        }
    }

    fun endExclusiveDetectorBenchmark() {
        liveAnalysisGateLock.withLock {
            exclusiveControlledBenchmarkActive = false
            liveAnalysisDrainedCondition.signalAll()
        }
    }

    /**
     * Attaches or clears an isolated experimental inference session (e.g. GPU delegate) for
     * live developer benchmarking. Callers must hold the exclusive benchmark gate via
     * [beginExclusiveDetectorBenchmark] around backend switches so no in-flight frame observes
     * a half-switched session.
     */
    fun setExperimentalBackendSession(session: ExperimentalInferenceSession?) {
        liveAnalysisGateLock.withLock {
            experimentalBackendSession = session
        }
    }

    fun activeExperimentalBackend(): InferenceBackend? = experimentalBackendSession?.backend

    init {
        // Initialize detector and align speech arbitrator generation from the very first frame.
        val success = detector.initialize()
        speechEventArbitrator?.invalidateGeneration(
            newGeneration = analysisGeneration.get(),
            stopActiveSpeech = false
        )
        speechEventArbitrator?.setWarningDeliveryListener { alert, outcome, generation ->
            if (analysisGeneration.get() != generation || !generationActive.get()) {
                return@setWarningDeliveryListener
            }
            when (outcome) {
                WarningDeliveryOutcome.STARTED -> Unit
                WarningDeliveryOutcome.COMPLETED ->
                    decisionEngine.onWarningSpeechDelivered(alert, elapsedTimeProvider())
                WarningDeliveryOutcome.FAILED_OR_REJECTED ->
                    decisionEngine.onWarningSpeechFailed(alert, elapsedTimeProvider(), retryable = true)
                WarningDeliveryOutcome.CANCELLED_OR_EXPIRED ->
                    decisionEngine.onWarningSpeechFailed(alert, elapsedTimeProvider(), retryable = false)
            }
        }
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

        val admittedLivePass = liveAnalysisGateLock.withLock {
            if (exclusiveControlledBenchmarkActive) {
                false
            } else {
                inFlightLiveAnalysisCount++
                true
            }
        }
        if (!admittedLivePass) {
            return FrameProcessingTimings(published = false)
        }
        try {
            return analyzeFrameInternal(frame, capturedGeneration, shouldPublishResult)
        } finally {
            liveAnalysisGateLock.withLock {
                inFlightLiveAnalysisCount = (inFlightLiveAnalysisCount - 1).coerceAtLeast(0)
                if (inFlightLiveAnalysisCount == 0) {
                    liveAnalysisDrainedCondition.signalAll()
                }
            }
        }
    }

    private fun analyzeFrameInternal(
        frame: CameraFrame,
        capturedGeneration: Long,
        shouldPublishResult: () -> Boolean
    ): FrameProcessingTimings {
        val expSession = experimentalBackendSession
        val initialDetectorState = detector.state.value
        if (expSession == null && initialDetectorState !is DetectorState.Ready) {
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
        } else if (expSession != null && !expSession.isReady()) {
            val expStatus = expSession.statusSnapshot()
            val reason = expStatus.failureReason ?: "Experimental ${expSession.backend.name} session not ready"
            var publishedError = false
            synchronized(commitLock) {
                if (isGenerationValid(capturedGeneration, shouldPublishResult)) {
                    _yoloState.value = YoloDebugState(
                        isReady = false,
                        statusCode = DetectorStatusCode.INFERENCE_ERROR,
                        statusMessage = "GPU SESSION NOT READY",
                        diagnosticDetails = reason,
                        analysisGeneration = capturedGeneration,
                        consecutiveErrors = _yoloState.value.consecutiveErrors + 1,
                        lastValidInferenceElapsedMs = _yoloState.value.lastValidInferenceElapsedMs
                    )
                    publishedError = true
                }
            }
            if (publishedError) {
                onBenchmarkSample?.invoke(
                    LiveInferenceSample(
                        completedElapsedMs = elapsedTimeProvider(),
                        published = false,
                        failed = true,
                        stageTimings = InferenceStageTimings.EMPTY,
                        errorMessage = reason
                    )
                )
            }
            return FrameProcessingTimings(published = false, errorMessage = reason)
        }

        val analysisStartElapsedMs = elapsedTimeProvider()
        val analysisStartNs = nanoTimeProvider()
        val frameMeta = frame.metadata
        val arrivalToAdmissionMs = if (frameMeta.arrivalElapsedMs > 0L) {
            (analysisStartElapsedMs - frameMeta.arrivalElapsedMs).coerceAtLeast(0L)
        } else {
            null
        }
        try {
            val rotationDegrees = frameMeta.rotationDegrees
            val conversionStartNs = nanoTimeProvider()
            val bitmap = frame.toBitmap()
            val conversionNs = (nanoTimeProvider() - conversionStartNs).coerceAtLeast(0L)
            val conversionDurationMs = conversionNs / 1_000_000L

            if (!isGenerationValid(capturedGeneration, shouldPublishResult)) {
                return FrameProcessingTimings(
                    published = false,
                    conversionDurationMs = conversionDurationMs,
                    stageTimings = InferenceStageTimings(conversionNs = conversionNs)
                )
            }

            val expOutcome = expSession?.detectWithTimings(bitmap, rotationDegrees)
            val timedResult = expOutcome?.timedResult ?: detector.detectWithTimings(bitmap, rotationDegrees)
            val detections = timedResult.detections
            val inferenceDoneElapsedMs = elapsedTimeProvider()
            val inferenceDurationMs = timedResult.detectorTotalNs / 1_000_000L
            var pendingSample: LiveInferenceSample? = null

            val result = synchronized(commitLock) {
                if (!isGenerationValid(capturedGeneration, shouldPublishResult)) {
                    return FrameProcessingTimings(
                        published = false,
                        conversionDurationMs = conversionDurationMs,
                        inferenceDurationMs = inferenceDurationMs,
                        totalProcessingDurationMs = (nanoTimeProvider() - analysisStartNs).coerceAtLeast(0L) / 1_000_000L
                    )
                }

                val currentDetectorState = detector.state.value
                val expFailed = expOutcome != null && !expOutcome.success
                if (expFailed || (expSession == null && currentDetectorState is DetectorState.InferenceError)) {
                    val totalNs = (nanoTimeProvider() - analysisStartNs).coerceAtLeast(0L)
                    val totalDurationMs = totalNs / 1_000_000L
                    val nextErrors = _yoloState.value.consecutiveErrors + 1
                    val errDetail = expOutcome?.errorMessage ?: currentDetectorState.diagnosticDetails
                    val errStatusMsg = if (expFailed) "GPU INFERENCE ERROR" else currentDetectorState.userStatusMessage
                    val stages = InferenceStageTimings(
                        conversionNs = conversionNs,
                        rotationPreprocessNs = timedResult.rotationPreprocessNs,
                        tensorPrepNs = timedResult.tensorPrepNs,
                        pixelExtractionNs = timedResult.pixelExtractionNs,
                        rgbNormalizeAndPackNs = timedResult.rgbNormalizeAndPackNs,
                        bulkBufferTransferNs = timedResult.bulkBufferTransferNs,
                        outputBufferPrepNs = timedResult.outputBufferPrepNs,
                        interpreterNs = timedResult.interpreterNs,
                        decodeNs = timedResult.decodeNs,
                        nmsNs = timedResult.nmsNs,
                        detectorTotalNs = timedResult.detectorTotalNs,
                        totalFrameProcessingNs = totalNs
                    )
                    val freshness = FrameFreshnessMetrics(
                        frameSource = frameMeta.source,
                        cameraWidth = frameMeta.width,
                        cameraHeight = frameMeta.height,
                        arrivalToAdmissionMs = arrivalToAdmissionMs,
                        analysisStartToCompletionMs = (inferenceDoneElapsedMs - analysisStartElapsedMs).coerceAtLeast(0L),
                        arrivalToInferenceCompletionMs = if (frameMeta.arrivalElapsedMs > 0L) {
                            (inferenceDoneElapsedMs - frameMeta.arrivalElapsedMs).coerceAtLeast(0L)
                        } else {
                            null
                        },
                        arrivalToPublicationMs = null
                    )
                    pendingSample = LiveInferenceSample(
                        completedElapsedMs = inferenceDoneElapsedMs,
                        published = false,
                        failed = true,
                        stageTimings = stages,
                        freshnessMetrics = freshness,
                        errorMessage = errDetail
                    )
                    _yoloState.value = YoloDebugState(
                        isReady = false,
                        statusCode = DetectorStatusCode.INFERENCE_ERROR,
                        statusMessage = errStatusMsg,
                        diagnosticDetails = errDetail,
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
                        errorMessage = errDetail,
                        stageTimings = stages,
                        freshnessMetrics = freshness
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
                    val decisionStartNs = nanoTimeProvider()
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
                    val decisionEngineNs = (nanoTimeProvider() - decisionStartNs).coerceAtLeast(0L)

                    // Notify speech arbitrator of expired tracks so reappearing objects remain announceable
                    if (decisionResult.expiredTracks.isNotEmpty()) {
                        speechEventArbitrator?.onTracksExpired(decisionResult.expiredTracks)
                    }

                    // Authoritative Single-Channel Speech Arbitrator scoped to capturedGeneration
                    val speechStartNs = nanoTimeProvider()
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
                    val speechSubmissionNs = (nanoTimeProvider() - speechStartNs).coerceAtLeast(0L)

                    val arbitratorQueued = speechEventArbitrator?.queuedCount ?: 0
                    val arbitratorSpeaking = speechEventArbitrator?.isSpeaking ?: false
                    val arbitratorActiveMsg = speechEventArbitrator?.activeAlert?.message

                    val currentTtsStatus = when {
                        arbitratorQueued > 0 -> "QUEUED ($arbitratorQueued)"
                        arbitratorSpeaking -> "SPEAKING"
                        decisionResult.newAlertEvent != null -> "SPOKEN"
                        else -> "IDLE"
                    }

                    val publishedElapsedMs = elapsedTimeProvider()
                    val totalNs = (nanoTimeProvider() - analysisStartNs).coerceAtLeast(0L)
                    val totalDurationMs = totalNs / 1_000_000L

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
                        lastValidInferenceElapsedMs = publishedElapsedMs,
                        activeHazards = decisionResult.activeHazards,
                        decisionDiagnostics = decisionResult.diagnostics
                    )

                    val stages = InferenceStageTimings(
                        conversionNs = conversionNs,
                        rotationPreprocessNs = timedResult.rotationPreprocessNs,
                        tensorPrepNs = timedResult.tensorPrepNs,
                        pixelExtractionNs = timedResult.pixelExtractionNs,
                        rgbNormalizeAndPackNs = timedResult.rgbNormalizeAndPackNs,
                        bulkBufferTransferNs = timedResult.bulkBufferTransferNs,
                        outputBufferPrepNs = timedResult.outputBufferPrepNs,
                        interpreterNs = timedResult.interpreterNs,
                        decodeNs = timedResult.decodeNs,
                        nmsNs = timedResult.nmsNs,
                        detectorTotalNs = timedResult.detectorTotalNs,
                        decisionEngineNs = decisionEngineNs,
                        speechSubmissionNs = speechSubmissionNs,
                        totalFrameProcessingNs = totalNs
                    )
                    val freshness = FrameFreshnessMetrics(
                        frameSource = frameMeta.source,
                        cameraWidth = frameMeta.width,
                        cameraHeight = frameMeta.height,
                        arrivalToAdmissionMs = arrivalToAdmissionMs,
                        analysisStartToCompletionMs = (inferenceDoneElapsedMs - analysisStartElapsedMs).coerceAtLeast(0L),
                        arrivalToInferenceCompletionMs = if (frameMeta.arrivalElapsedMs > 0L) {
                            (inferenceDoneElapsedMs - frameMeta.arrivalElapsedMs).coerceAtLeast(0L)
                        } else {
                            null
                        },
                        arrivalToPublicationMs = if (frameMeta.arrivalElapsedMs > 0L) {
                            (publishedElapsedMs - frameMeta.arrivalElapsedMs).coerceAtLeast(0L)
                        } else {
                            null
                        }
                    )
                    pendingSample = LiveInferenceSample(
                        completedElapsedMs = publishedElapsedMs,
                        published = true,
                        failed = false,
                        stageTimings = stages,
                        freshnessMetrics = freshness,
                        detectionCount = detections.size,
                        selectedHazardCount = decisionResult.activeHazards.size
                    )
                    FrameProcessingTimings(
                        published = true,
                        conversionDurationMs = conversionDurationMs,
                        inferenceDurationMs = inferenceDurationMs,
                        totalProcessingDurationMs = totalDurationMs,
                        stageTimings = stages,
                        freshnessMetrics = freshness
                    )
                }
            }
            pendingSample?.let { onBenchmarkSample?.invoke(it) }
            onEvaluationUpdated?.invoke()
            return result
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing YOLO frame analysis", t)
            val errMsg = t.localizedMessage ?: "Unknown analysis failure"
            val totalNs = (nanoTimeProvider() - analysisStartNs).coerceAtLeast(0L)
            val totalDurationMs = totalNs / 1_000_000L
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
                onBenchmarkSample?.invoke(
                    LiveInferenceSample(
                        completedElapsedMs = elapsedTimeProvider(),
                        published = false,
                        failed = true,
                        stageTimings = InferenceStageTimings(totalFrameProcessingNs = totalNs),
                        errorMessage = errMsg
                    )
                )
                onEvaluationUpdated?.invoke()
            }
            return FrameProcessingTimings(
                published = false,
                totalProcessingDurationMs = totalDurationMs,
                errorMessage = errMsg,
                stageTimings = InferenceStageTimings(totalFrameProcessingNs = totalNs)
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
     * becomes stale without disrupting camera/health stale-age timestamps, and advances
     * [analysisGeneration] so any in-flight older frame cannot commit stale hazards afterward.
     */
    fun clearObsoleteHazards(reason: String? = null): Long {
        val newGeneration: Long
        synchronized(transitionLock) {
            synchronized(commitLock) {
                newGeneration = analysisGeneration.incrementAndGet()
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
                    analysisGeneration = newGeneration,
                    decisionDiagnostics = DecisionDiagnostics()
                )
            }
            val preservedSessionId = "obstacle_gen_$newGeneration"
            if (speechEventArbitrator != null) {
                speechEventArbitrator.invalidateGeneration(newGeneration, stopActiveSpeech = true)
            } else {
                speechController?.stopForSourceExcludingSession(SpeechSource.OBSTACLE, preservedSessionId)
            }
        }
        onEvaluationUpdated?.invoke()
        return newGeneration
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

