package com.bibin.visioneye.ai

import android.os.SystemClock
import android.util.Log
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.frame.VisionFrame
import com.bibin.visioneye.camera.frame.VisionFrameAnalyzer
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.fusion.decision.DecisionEngine
import com.bibin.visioneye.fusion.decision.DefaultDecisionEngine
import com.bibin.visioneye.fusion.decision.TrackingDiagnostics
import com.bibin.visioneye.speech.DefaultSpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechArbitratorState
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.toSpeechPriority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class SpatialConfigSnapshot(
    val leftZoneBoundary: Float = 0.33f,
    val rightZoneBoundary: Float = 0.67f,
    val directionHysteresisMargin: Float = 0.03f,
    val directionPersistenceObservations: Int = 2,
    val proximitySmoothingAlpha: Float = 0.35f,
    val proximityHysteresisMargin: Float = 0.04f,
    val proximityPersistenceObservations: Int = 2
)

/**
 * Diagnostic and development output state for YOLO object detection and alert selection.
 *
 * Separates raw valid detections, stabilized active obstacle candidates ([relevantObstacles]),
 * cooldown-gated speech selection ([selectedAlerts]), and suppression/recovery diagnostics.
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
    val relevantObstacles: List<AlertCandidate> = emptyList(),
    val suppressedAlertCount: Int = 0,
    val ttsStatus: String = "IDLE",
    val newAlertEvent: AlertCandidate? = null,
    val ttsQueuedCount: Int = 0,
    val ttsActiveMessage: String? = null,
    val isInitializing: Boolean = statusCode == DetectorStatusCode.INITIALIZING,
    val initializationError: String? = null,
    val lastValidFrameTimestampMs: Long = 0L,
    val currentInferenceError: String? = null,
    val recoveryAttemptCount: Int = 0,
    val isRecoveryExhausted: Boolean = false,
    val isFrameStale: Boolean = false,
    val activeDetectionCount: Int = detections.size,
    val eligibleSpeechCandidateCount: Int = selectedAlerts.size,
    val trackingDiagnostics: TrackingDiagnostics = TrackingDiagnostics(),
    val spatialConfig: SpatialConfigSnapshot = SpatialConfigSnapshot(),
    val announcementDiagnostics: SpeechArbitratorState = SpeechArbitratorState(),
    val visibilityDiagnostics: VisibilityDiagnostics = VisibilityDiagnostics(),
    val performanceDiagnostics: PerformanceDiagnosticsSnapshot = PerformanceDiagnosticsSnapshot()
) {
    /** Always derived dynamically so `.copy(relevantObstacles = ...)` can never leave primaryAlert stale. */
    val primaryAlert: AlertCandidate?
        get() = relevantObstacles.firstOrNull() ?: selectedAlerts.firstOrNull()

    /** Always derived dynamically from current alert/detection lists. */
    val alertStatus: String
        get() = when {
            selectedAlerts.isNotEmpty() -> "ACTIVE"
            relevantObstacles.isNotEmpty() -> "COOLDOWN"
            detections.isNotEmpty() -> "STABILIZING"
            else -> "IDLE"
        }

    /** True when relevant obstacles exist visually while speech selection is in cooldown. */
    val isInSpeechCooldown: Boolean
        get() = relevantObstacles.isNotEmpty() && selectedAlerts.isEmpty()
}

/**
 * Connects the source-independent frame pipeline to [ObjectDetector] and [DecisionEngine].
 *
 * Implements [VisionFrameAnalyzer] to consume scheduled [VisionFrame] instances at the configured rate (~5 FPS),
 * offloaded to a background thread, arbitrates alerts via [decisionEngine], triggers
 * single-channel acoustic feedback via [speechEventArbitrator], and streams detection results to [yoloState].
 */
class YoloFrameAnalyzer(
    private val detector: ObjectDetector,
    val decisionEngine: DecisionEngine = DefaultDecisionEngine(),
    val speechController: SpeechController? = null,
    val speechEventArbitrator: SpeechEventArbitrator? = speechController?.let {
        DefaultSpeechEventArbitrator(
            speechController = it,
            clock = { safeMonotonicMs() }
        )
    },
    initializeEagerly: Boolean = true,
    val visibilityAssessor: VisibilityAssessor = VisibilityAssessor(),
    private val diagnosticsProvider: (() -> FrameAnalysisDiagnostics)? = null
) : VisionFrameAnalyzer {

    private val _yoloState = MutableStateFlow(YoloDebugState())
    val yoloState: StateFlow<YoloDebugState> = _yoloState.asStateFlow()

    val performanceTracker = RollingPerformanceTracker()

    private val activeSessionGeneration = AtomicLong(0L)
    private val initInFlight = AtomicBoolean(false)

    @Volatile
    private var isSessionActive: Boolean = initializeEagerly

    @Volatile
    private var hasAnnouncedModeReadyForSession: Boolean = false

    @Volatile
    private var hasAnnouncedFailureForSession: Boolean = false

    @Volatile
    private var hasAnnouncedInferenceFailureForSession: Boolean = false

    @Volatile
    private var hasAnnouncedFrameStallForSession: Boolean = false

    init {
        speechEventArbitrator?.setOnAnnouncementRejectedOrCancelledCallback { unspokenTrackIds ->
            unspokenTrackIds.forEach { decisionEngine.onTrackAnnouncementNotSpoken(it) }
        }
        if (initializeEagerly) {
            val success = detector.initialize()
            updateStatusFromDetectorState(success)
        } else {
            updateStatusFromDetectorState(detector.state.value is DetectorState.Ready)
        }
    }

    /**
     * Marks a NAVIGATE (or diagnostic detection) session active so frames can be processed.
     */
    fun activateSession(announceReadyIfAlreadyInitialized: Boolean = false) {
        val gen = activeSessionGeneration.incrementAndGet()
        isSessionActive = true
        hasAnnouncedModeReadyForSession = false
        hasAnnouncedFailureForSession = false
        hasAnnouncedInferenceFailureForSession = false
        hasAnnouncedFrameStallForSession = false
        decisionEngine.resetTracking("Session started")
        visibilityAssessor.reset()
        performanceTracker.reset()
        speechEventArbitrator?.clear(stopActiveSpeech = false)
        speechEventArbitrator?.beginSession(
            sessionId = speechController?.currentSessionId(VisionMode.NAVIGATE),
            sessionGeneration = gen
        )
        val currentState = detector.state.value
        updateStatusFromDetectorState(currentState is DetectorState.Ready)
        if (announceReadyIfAlreadyInitialized && currentState is DetectorState.Ready) {
            hasAnnouncedModeReadyForSession = true
            speechController?.announceMode(VisionMode.NAVIGATE)
        }
    }

    /**
     * Serializes off-main-thread model initialization on [executor].
     */
    fun ensureInitializedAsync(executor: Executor, announceOnReady: Boolean = true) {
        val currentState = detector.state.value
        if (currentState is DetectorState.Ready) {
            updateStatusFromDetectorState(true)
            if (announceOnReady && isSessionActive && !hasAnnouncedModeReadyForSession) {
                hasAnnouncedModeReadyForSession = true
                speechController?.announceMode(VisionMode.NAVIGATE)
            }
            return
        }

        if (isDeterministicFailureState(currentState)) {
            updateStatusFromDetectorState(false)
            if (isSessionActive && !hasAnnouncedFailureForSession) {
                hasAnnouncedFailureForSession = true
                announceNavigateUnavailable("Object detection unavailable.")
            }
            return
        }

        if (!initInFlight.compareAndSet(false, true)) {
            return
        }

        val targetGen = activeSessionGeneration.get()
        _yoloState.value = _yoloState.value.copy(
            isReady = false,
            statusCode = DetectorStatusCode.INITIALIZING,
            statusMessage = "INITIALIZING",
            detections = emptyList(),
            selectedAlerts = emptyList(),
            relevantObstacles = emptyList(),
            suppressedAlertCount = 0,
            newAlertEvent = null,
            activeDetectionCount = 0,
            eligibleSpeechCandidateCount = 0,
            isInitializing = true,
            initializationError = null
        )

        executor.execute {
            try {
                val success = detector.initialize()
                if (!isSessionActive || activeSessionGeneration.get() != targetGen) {
                    return@execute
                }
                updateStatusFromDetectorState(success)
                if (success) {
                    if (announceOnReady && !hasAnnouncedModeReadyForSession) {
                        hasAnnouncedModeReadyForSession = true
                        speechController?.announceMode(VisionMode.NAVIGATE)
                    }
                } else if (!hasAnnouncedFailureForSession) {
                    hasAnnouncedFailureForSession = true
                    announceNavigateUnavailable("Object detection unavailable.")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Background YOLO initialization failed", t)
                if (isSessionActive && activeSessionGeneration.get() == targetGen) {
                    _yoloState.value = _yoloState.value.copy(
                        isReady = false,
                        statusCode = DetectorStatusCode.MODEL_LOAD_ERROR,
                        statusMessage = "MODEL LOAD ERROR",
                        diagnosticDetails = t.localizedMessage,
                        initializationError = t.localizedMessage,
                        isInitializing = false
                    )
                    if (!hasAnnouncedFailureForSession) {
                        hasAnnouncedFailureForSession = true
                        announceNavigateUnavailable("Object detection unavailable.")
                    }
                }
            } finally {
                initInFlight.set(false)
            }
        }
    }

    /**
     * Explicit user-triggered retry after automatic recovery is exhausted or initialization failed.
     */
    fun retryInitialization(executor: Executor) {
        if (!initInFlight.compareAndSet(false, true)) {
            return
        }
        val targetGen = activeSessionGeneration.get()
        hasAnnouncedFailureForSession = false
        hasAnnouncedInferenceFailureForSession = false
        _yoloState.value = _yoloState.value.copy(
            isReady = false,
            statusCode = DetectorStatusCode.INITIALIZING,
            statusMessage = "INITIALIZING",
            detections = emptyList(),
            selectedAlerts = emptyList(),
            relevantObstacles = emptyList(),
            suppressedAlertCount = 0,
            newAlertEvent = null,
            activeDetectionCount = 0,
            eligibleSpeechCandidateCount = 0,
            isInitializing = true,
            initializationError = null,
            currentInferenceError = null,
            isRecoveryExhausted = false
        )
        executor.execute {
            try {
                val success = detector.retryInitialize()
                if (!isSessionActive || activeSessionGeneration.get() != targetGen) {
                    return@execute
                }
                updateStatusFromDetectorState(success)
                if (success) {
                    announceNavigateNotice("Object detection ready.")
                } else {
                    hasAnnouncedFailureForSession = true
                    announceNavigateUnavailable("Object detection unavailable.")
                }
            } finally {
                initInFlight.set(false)
            }
        }
    }

    override fun analyze(frame: VisionFrame) {
        val sessionGen = activeSessionGeneration.get()
        if (frame.isReleased || !isSessionActive) return

        if (frame.width <= 0 || frame.height <= 0) {
            Log.w(TAG, "Ignoring frame with invalid dimensions: ${frame.width}x${frame.height}")
            return
        }

        val nowUptime = SystemClock.uptimeMillis()
        var recoveredFromInferenceError = false

        when (val detectorState = detector.state.value) {
            is DetectorState.Uninitialized -> {
                if (!initInFlight.compareAndSet(false, true)) {
                    updateStatusFromDetectorState(false)
                    return
                }
                val success = try {
                    detector.initialize()
                } finally {
                    initInFlight.set(false)
                }
                if (!isSessionActive || activeSessionGeneration.get() != sessionGen) return
                updateStatusFromDetectorState(success)
                if (!success) {
                    if (!hasAnnouncedFailureForSession) {
                        hasAnnouncedFailureForSession = true
                        announceNavigateUnavailable("Object detection unavailable.")
                    }
                    return
                }
            }
            is DetectorState.InferenceError -> {
                val recovered = detector.attemptBoundedRecovery(nowUptime)
                if (!isSessionActive || activeSessionGeneration.get() != sessionGen) return
                if (!recovered) {
                    clearActiveObstacleState()
                    val postRecoveryState = detector.state.value
                    _yoloState.value = YoloDebugState(
                        isReady = false,
                        statusCode = postRecoveryState.statusCode,
                        statusMessage = postRecoveryState.userStatusMessage,
                        diagnosticDetails = postRecoveryState.diagnosticDetails,
                        currentInferenceError = postRecoveryState.diagnosticDetails,
                        recoveryAttemptCount = detector.recoveryAttemptCount,
                        isRecoveryExhausted = detector.isRecoveryExhausted,
                        lastValidFrameTimestampMs = nowUptime,
                        spatialConfig = currentSpatialConfigSnapshot(),
                        performanceDiagnostics = _yoloState.value.performanceDiagnostics.copy(
                            bufferStats = detector.getBufferStats()
                        )
                    )
                    if (detector.isRecoveryExhausted && !hasAnnouncedInferenceFailureForSession) {
                        hasAnnouncedInferenceFailureForSession = true
                        announceNavigateUnavailable("Visual assistance interrupted.")
                    }
                    return
                }
                recoveredFromInferenceError = true
            }
            is DetectorState.ModelMissing,
            is DetectorState.ModelLoadError,
            is DetectorState.ModelSchemaMismatch,
            is DetectorState.Closed -> {
                clearActiveObstacleState()
                updateStatusFromDetectorState(false)
                if (!hasAnnouncedFailureForSession) {
                    hasAnnouncedFailureForSession = true
                    announceNavigateUnavailable("Object detection unavailable.")
                }
                return
            }
            is DetectorState.Ready -> Unit
            is DetectorState.ModelNotFound,
            is DetectorState.Error -> {
                clearActiveObstacleState()
                updateStatusFromDetectorState(false)
                return
            }
        }

        hasAnnouncedFrameStallForSession = false
        val startTime = SystemClock.uptimeMillis()
        val analysisStartNs = System.nanoTime()
        var frameBitmap: android.graphics.Bitmap? = null
        var reusedSourceBitmap = false
        var conversionOutcome: Boolean? = null
        val sourceWidth = frame.width
        val sourceHeight = frame.height
        val rotationDegrees = frame.rotationDegrees
        try {
            val visibilityEval = visibilityAssessor.assessFrame(frame, nowUptime)
            val conversionStartNs = System.nanoTime()
            val conversionResult = try {
                frame.toBitmapResult()
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to decode camera frame to Bitmap: ${t.localizedMessage}")
                _yoloState.value = _yoloState.value.copy(
                    lastValidFrameTimestampMs = nowUptime,
                    isFrameStale = false,
                    newAlertEvent = null,
                    visibilityDiagnostics = visibilityEval.diagnostics
                )
                return
            }
            frameBitmap = conversionResult.bitmap
            reusedSourceBitmap = conversionResult.reusedDestination
            conversionOutcome = conversionResult.reusedDestination
            val frameConversionMs = (System.nanoTime() - conversionStartNs).coerceAtLeast(0L) / 1_000_000.0

            val telemetry = detector.detectWithTelemetry(frameBitmap, rotationDegrees)
            val detections = telemetry.detections
            val elapsedMs = SystemClock.uptimeMillis() - startTime

            if (!isSessionActive || activeSessionGeneration.get() != sessionGen) {
                return
            }

            val currentDetectorState = detector.state.value
            if (currentDetectorState is DetectorState.InferenceError || !telemetry.inferenceSucceeded) {
                val totalFailedAnalysisMs = (System.nanoTime() - analysisStartNs).coerceAtLeast(0L) / 1_000_000.0
                val frameDiag = diagnosticsProvider?.invoke()
                val sensorAgeMs = computeReliableSensorAgeMs(frame.timestampNs) ?: frameDiag?.frameAgeMs
                val perfSnapshot = performanceTracker.recordFrame(
                    admissionUptimeMs = nowUptime,
                    frameConversionMs = frameConversionMs,
                    preprocessingMs = telemetry.preprocessingMs,
                    tensorPreparationMs = telemetry.tensorPreparationMs,
                    inferenceMs = telemetry.inferenceMs,
                    postprocessingMs = telemetry.postprocessingMs,
                    trackingAndSpatialMs = 0.0,
                    relevanceAndRankingMs = 0.0,
                    totalAnalysisMs = totalFailedAnalysisMs,
                    frameAgeAtPublishMs = sensorAgeMs?.let { it + totalFailedAnalysisMs.toLong() }
                        ?: totalFailedAnalysisMs.toLong(),
                    frameAgeSourceLabel = if (sensorAgeMs != null) "Sensor+Pipeline" else "PipelineOnly",
                    inferenceSucceeded = false,
                    cameraArrivalFps = frameDiag?.receivedFps ?: 0.0,
                    analyzedFps = frameDiag?.processedInferenceFps ?: 0.0,
                    schedulerDroppedCount = frameDiag?.droppedOrSkippedFrameCount ?: 0L,
                    bufferStats = telemetry.bufferStats,
                    sourceWidth = sourceWidth,
                    sourceHeight = sourceHeight,
                    frameRotationDegrees = rotationDegrees,
                    sourceConversionReused = conversionOutcome
                )
                clearActiveObstacleState()
                _yoloState.value = YoloDebugState(
                    isReady = false,
                    statusCode = DetectorStatusCode.INFERENCE_ERROR,
                    statusMessage = currentDetectorState.userStatusMessage,
                    diagnosticDetails = currentDetectorState.diagnosticDetails,
                    inferenceTimeMs = elapsedMs,
                    lastValidFrameTimestampMs = nowUptime,
                    currentInferenceError = currentDetectorState.diagnosticDetails,
                    recoveryAttemptCount = detector.recoveryAttemptCount,
                    isRecoveryExhausted = detector.isRecoveryExhausted,
                    visibilityDiagnostics = visibilityEval.diagnostics,
                    performanceDiagnostics = perfSnapshot
                )
                return
            }

            if (hasAnnouncedInferenceFailureForSession) {
                hasAnnouncedInferenceFailureForSession = false
                announceNavigateNotice("Visual assistance restored.")
            }

            if (visibilityEval.shouldSpeakLimitedWarning && visibilityEval.warningMessage != null) {
                speechController?.submit(
                    SpeechEvent(
                        message = visibilityEval.warningMessage,
                        source = SpeechSource.SYSTEM,
                        priority = SpeechPriority.BACKGROUND_INFO,
                        mode = VisionMode.NAVIGATE,
                        deduplicationKey = "navigate_limited_visibility",
                        sessionId = speechController.currentSessionId(VisionMode.NAVIGATE)
                    )
                )
            }

            // Execute rule-based context-aware decision engine with monotonic elapsed time
            val monotonicTimestampMs = SystemClock.uptimeMillis().takeIf { it > 0L } ?: System.currentTimeMillis()
            val decisionResult = decisionEngine.process(detections, monotonicTimestampMs)

            // Notify SpeechEventArbitrator of genuinely expired tracks before submitting new alerts
            if (speechEventArbitrator != null && decisionResult.disappearedObjects.isNotEmpty()) {
                val activeKeys = decisionResult.relevantObstacles
                    .map { "${it.className}|${it.position.name}|${it.proximity.name}" }
                    .toSet()
                val activeClasses = decisionResult.relevantObstacles
                    .map { it.className.lowercase() }
                    .toSet()

                for (disappeared in decisionResult.disappearedObjects) {
                    speechEventArbitrator.onTrackDisappeared(disappeared.trackId)
                    val key = "${disappeared.className}|${disappeared.lastPosition.name}|${disappeared.lastProximity.name}"
                    if (!activeKeys.contains(key)) {
                        speechEventArbitrator.onAlertKeyDisappeared(
                            disappeared.className,
                            disappeared.lastPosition,
                            disappeared.lastProximity
                        )
                    }
                    if (!activeClasses.contains(disappeared.className.lowercase())) {
                        speechEventArbitrator.onObjectDisappeared(disappeared.className)
                    }
                }
            }

            // Authoritative Single-Channel Speech Arbitrator:
            // Submit selected alerts through OD-3D bounded grouping/session-fenced pipeline.
            val activeTrackIds = decisionResult.trackingDiagnostics.activeTrackIds.toSet()
            if (speechEventArbitrator != null) {
                val alertsToSubmit = if (decisionResult.newAlertEvents.isNotEmpty()) {
                    decisionResult.newAlertEvents
                } else if (decisionResult.newAlertEvent != null) {
                    listOf(decisionResult.newAlertEvent)
                } else {
                    emptyList()
                }
                if (alertsToSubmit.isEmpty()) {
                    speechEventArbitrator.onFrameHeartbeat(activeTrackIds)
                } else {
                    speechEventArbitrator.submitObstacleBatch(
                        alerts = alertsToSubmit,
                        activeTrackIds = activeTrackIds,
                        sessionGeneration = sessionGen
                    )
                }
            } else {
                decisionResult.newAlertEvent?.let { newAlert ->
                    speechController?.submit(
                        SpeechEvent(
                            message = newAlert.spokenMessage,
                            source = SpeechSource.OBSTACLE,
                            priority = newAlert.priority.toSpeechPriority(),
                            mode = VisionMode.NAVIGATE,
                            deduplicationKey = newAlert.deduplicationKey,
                            sessionId = speechController.currentSessionId(VisionMode.NAVIGATE)
                        )
                    )
                }
            }

            val arbState = speechEventArbitrator?.state?.value ?: SpeechArbitratorState()
            val arbitratorQueued = speechEventArbitrator?.queuedCount ?: 0
            val arbitratorSpeaking = speechEventArbitrator?.isSpeaking ?: false
            val arbitratorActiveMsg = arbState.activeAlertMessage ?: speechEventArbitrator?.activeAlert?.spokenMessage

            val currentTtsStatus = when {
                arbitratorQueued > 0 -> "QUEUED ($arbitratorQueued)"
                arbitratorSpeaking -> "SPEAKING"
                decisionResult.newAlertEvent != null -> "SPOKEN"
                else -> "IDLE"
            }

            val observedDetections = if (decisionResult.trackedDetections.isNotEmpty()) {
                decisionResult.trackedDetections
            } else {
                detections
            }

            val totalAnalysisMs = (System.nanoTime() - analysisStartNs).coerceAtLeast(0L) / 1_000_000.0
            val trackingAndSpatialMs = decisionResult.trackingDiagnostics.associationDurationUs / 1_000.0
            val relevanceAndRankingMs = decisionResult.trackingDiagnostics.relevanceRankingDurationUs / 1_000.0
            val frameDiag = diagnosticsProvider?.invoke()
            val sensorAgeAtAdmissionMs = computeReliableSensorAgeMs(frame.timestampNs) ?: frameDiag?.frameAgeMs
            val frameAgeAtPublishMs = sensorAgeAtAdmissionMs?.let { it + totalAnalysisMs.toLong() }
                ?: totalAnalysisMs.toLong()
            val frameAgeSourceLabel = if (sensorAgeAtAdmissionMs != null) {
                "Sensor+Pipeline"
            } else {
                "PipelineOnly"
            }
            val perfSnapshot = performanceTracker.recordFrame(
                admissionUptimeMs = nowUptime,
                frameConversionMs = frameConversionMs,
                preprocessingMs = telemetry.preprocessingMs,
                tensorPreparationMs = telemetry.tensorPreparationMs,
                inferenceMs = telemetry.inferenceMs,
                postprocessingMs = telemetry.postprocessingMs,
                trackingAndSpatialMs = trackingAndSpatialMs,
                relevanceAndRankingMs = relevanceAndRankingMs,
                totalAnalysisMs = totalAnalysisMs,
                frameAgeAtPublishMs = frameAgeAtPublishMs,
                frameAgeSourceLabel = frameAgeSourceLabel,
                inferenceSucceeded = true,
                cameraArrivalFps = frameDiag?.receivedFps ?: 0.0,
                analyzedFps = frameDiag?.processedInferenceFps ?: 0.0,
                schedulerDroppedCount = frameDiag?.droppedOrSkippedFrameCount ?: 0L,
                bufferStats = telemetry.bufferStats,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                frameRotationDegrees = rotationDegrees,
                sourceConversionReused = conversionOutcome
            )

            _yoloState.value = YoloDebugState(
                isReady = true,
                statusCode = DetectorStatusCode.MODEL_READY,
                statusMessage = "READY",
                diagnosticDetails = null,
                inferenceTimeMs = elapsedMs,
                detections = observedDetections,
                lastInferenceTimestamp = System.currentTimeMillis(),
                selectedAlerts = decisionResult.selectedAlerts,
                suppressedAlertCount = decisionResult.suppressedCount,
                newAlertEvent = decisionResult.newAlertEvent,
                ttsStatus = currentTtsStatus,
                ttsQueuedCount = arbitratorQueued,
                ttsActiveMessage = arbitratorActiveMsg,
                relevantObstacles = decisionResult.relevantObstacles,
                isInitializing = false,
                initializationError = null,
                lastValidFrameTimestampMs = nowUptime,
                currentInferenceError = null,
                recoveryAttemptCount = detector.recoveryAttemptCount,
                isRecoveryExhausted = detector.isRecoveryExhausted,
                isFrameStale = false,
                activeDetectionCount = detections.size,
                eligibleSpeechCandidateCount = decisionResult.trackingDiagnostics.speechEligibleCount,
                trackingDiagnostics = decisionResult.trackingDiagnostics,
                spatialConfig = currentSpatialConfigSnapshot(),
                announcementDiagnostics = arbState,
                visibilityDiagnostics = visibilityEval.diagnostics,
                performanceDiagnostics = perfSnapshot
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing YOLO frame analysis", t)
            val totalFailedAnalysisMs = (System.nanoTime() - analysisStartNs).coerceAtLeast(0L) / 1_000_000.0
            val frameDiag = diagnosticsProvider?.invoke()
            val perfSnapshot = performanceTracker.recordFrame(
                admissionUptimeMs = nowUptime,
                frameConversionMs = 0.0,
                preprocessingMs = 0.0,
                tensorPreparationMs = 0.0,
                inferenceMs = 0.0,
                postprocessingMs = 0.0,
                trackingAndSpatialMs = 0.0,
                relevanceAndRankingMs = 0.0,
                totalAnalysisMs = totalFailedAnalysisMs,
                frameAgeAtPublishMs = totalFailedAnalysisMs.toLong(),
                frameAgeSourceLabel = "PipelineOnly",
                inferenceSucceeded = false,
                cameraArrivalFps = frameDiag?.receivedFps ?: 0.0,
                analyzedFps = frameDiag?.processedInferenceFps ?: 0.0,
                schedulerDroppedCount = frameDiag?.droppedOrSkippedFrameCount ?: 0L,
                bufferStats = detector.getBufferStats(),
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                frameRotationDegrees = rotationDegrees,
                sourceConversionReused = conversionOutcome
            )
            clearActiveObstacleState("Analysis exception")
            _yoloState.value = YoloDebugState(
                isReady = false,
                statusCode = DetectorStatusCode.INFERENCE_ERROR,
                statusMessage = "INFERENCE ERROR",
                diagnosticDetails = t.localizedMessage ?: "Unknown analysis failure",
                lastValidFrameTimestampMs = nowUptime,
                currentInferenceError = t.localizedMessage ?: "Unknown analysis failure",
                recoveryAttemptCount = detector.recoveryAttemptCount,
                isRecoveryExhausted = detector.isRecoveryExhausted,
                trackingDiagnostics = TrackingDiagnostics(
                    lastResetReason = "Analysis exception",
                    leftZoneBoundary = decisionEngine.config.leftZoneBoundary,
                    rightZoneBoundary = decisionEngine.config.rightZoneBoundary
                ),
                spatialConfig = currentSpatialConfigSnapshot(),
                performanceDiagnostics = perfSnapshot
            )
        } finally {
            if (!reusedSourceBitmap && frameBitmap != null && !frameBitmap.isRecycled) {
                frameBitmap.recycle()
            }
        }
    }

    /**
     * Clears stale detections and alerts when the camera becomes unavailable.
     */
    fun onCameraUnavailable(reason: String, announce: Boolean = true) {
        activeSessionGeneration.incrementAndGet()
        isSessionActive = false
        val resetReason = "Camera unavailable: $reason"
        clearActiveObstacleState(resetReason)
        val detState = detector.state.value
        val arbState = speechEventArbitrator?.state?.value ?: SpeechArbitratorState()
        _yoloState.value = YoloDebugState(
            isReady = detState is DetectorState.Ready,
            statusCode = detState.statusCode,
            statusMessage = detState.userStatusMessage,
            diagnosticDetails = reason,
            initializationError = if (isDeterministicFailureState(detState)) detState.diagnosticDetails else null,
            recoveryAttemptCount = detector.recoveryAttemptCount,
            isRecoveryExhausted = detector.isRecoveryExhausted,
            trackingDiagnostics = TrackingDiagnostics(
                lastResetReason = resetReason,
                leftZoneBoundary = decisionEngine.config.leftZoneBoundary,
                rightZoneBoundary = decisionEngine.config.rightZoneBoundary
            ),
            spatialConfig = currentSpatialConfigSnapshot(),
            announcementDiagnostics = arbState
        )
        if (announce && !hasAnnouncedFailureForSession) {
            hasAnnouncedFailureForSession = true
            announceNavigateUnavailable("Camera unavailable. Visual assistance stopped.")
        }
    }

    /**
     * Marks visual stream stale when no valid camera frames arrive within the watchdog window.
     */
    fun onFrameStalled(announce: Boolean = true) {
        if (!isSessionActive) return
        clearActiveObstacleState("Frame stream stalled")
        val detState = detector.state.value
        val arbState = speechEventArbitrator?.state?.value ?: SpeechArbitratorState()
        _yoloState.value = _yoloState.value.copy(
            detections = emptyList(),
            selectedAlerts = emptyList(),
            relevantObstacles = emptyList(),
            suppressedAlertCount = 0,
            newAlertEvent = null,
            activeDetectionCount = 0,
            eligibleSpeechCandidateCount = 0,
            isFrameStale = true,
            statusMessage = if (detState is DetectorState.Ready) "FRAME STALLED" else detState.userStatusMessage,
            diagnosticDetails = "No recent camera frames received",
            trackingDiagnostics = TrackingDiagnostics(
                lastResetReason = "Frame stream stalled",
                leftZoneBoundary = decisionEngine.config.leftZoneBoundary,
                rightZoneBoundary = decisionEngine.config.rightZoneBoundary
            ),
            spatialConfig = currentSpatialConfigSnapshot(),
            announcementDiagnostics = arbState
        )
        if (announce && !hasAnnouncedFrameStallForSession) {
            hasAnnouncedFrameStallForSession = true
            announceNavigateUnavailable("Visual assistance interrupted. Waiting for live camera frames.")
        }
    }

    private fun clearActiveObstacleState(reason: String = "Obstacle state cleared") {
        decisionEngine.resetTracking(reason)
        visibilityAssessor.reset()
        if (speechEventArbitrator != null) {
            speechEventArbitrator.clear(stopActiveSpeech = true)
        } else {
            speechController?.stopForSource(SpeechSource.OBSTACLE)
        }
    }

    private fun updateStatusFromDetectorState(initSuccess: Boolean) {
        val state = detector.state.value
        val initError = if (isDeterministicFailureState(state)) state.diagnosticDetails else null
        val infError = if (state is DetectorState.InferenceError) state.diagnosticDetails else null
        _yoloState.value = YoloDebugState(
            isReady = state is DetectorState.Ready && initSuccess,
            statusCode = state.statusCode,
            statusMessage = state.userStatusMessage,
            diagnosticDetails = state.diagnosticDetails,
            isInitializing = state is DetectorState.Uninitialized,
            initializationError = initError,
            currentInferenceError = infError,
            recoveryAttemptCount = detector.recoveryAttemptCount,
            isRecoveryExhausted = detector.isRecoveryExhausted,
            trackingDiagnostics = TrackingDiagnostics(
                leftZoneBoundary = decisionEngine.config.leftZoneBoundary,
                rightZoneBoundary = decisionEngine.config.rightZoneBoundary
            ),
            spatialConfig = currentSpatialConfigSnapshot()
        )
    }

    private fun currentSpatialConfigSnapshot(): SpatialConfigSnapshot {
        val cfg = decisionEngine.config
        return SpatialConfigSnapshot(
            leftZoneBoundary = cfg.leftZoneBoundary,
            rightZoneBoundary = cfg.rightZoneBoundary,
            directionHysteresisMargin = cfg.directionHysteresisMargin,
            directionPersistenceObservations = cfg.directionPersistenceObservations,
            proximitySmoothingAlpha = cfg.proximitySmoothingAlpha,
            proximityHysteresisMargin = cfg.proximityHysteresisMargin,
            proximityPersistenceObservations = cfg.proximityPersistenceObservations
        )
    }

    private fun isDeterministicFailureState(state: DetectorState): Boolean =
        state is DetectorState.ModelMissing ||
            state is DetectorState.ModelLoadError ||
            state is DetectorState.ModelSchemaMismatch ||
            state is DetectorState.Closed ||
            state is DetectorState.ModelNotFound ||
            state is DetectorState.Error

    private fun announceNavigateUnavailable(message: String) {
        speechController?.submit(
            SpeechEvent(
                message = message,
                source = SpeechSource.SYSTEM,
                priority = SpeechPriority.NORMAL,
                mode = VisionMode.NAVIGATE,
                deduplicationKey = "navigate_unavailable_${message.lowercase()}",
                sessionId = speechController.currentSessionId(VisionMode.NAVIGATE)
            )
        )
    }

    private fun announceNavigateNotice(message: String) {
        speechController?.submit(
            SpeechEvent(
                message = message,
                source = SpeechSource.SYSTEM,
                priority = SpeechPriority.NORMAL,
                mode = VisionMode.NAVIGATE,
                deduplicationKey = "navigate_notice_${message.lowercase()}",
                sessionId = speechController.currentSessionId(VisionMode.NAVIGATE)
            )
        )
    }

    /**
     * Resets detection output state when camera stops or mode changes.
     */
    fun reset(reason: String = "Session reset") {
        activeSessionGeneration.incrementAndGet()
        isSessionActive = false
        hasAnnouncedModeReadyForSession = false
        hasAnnouncedFailureForSession = false
        hasAnnouncedInferenceFailureForSession = false
        hasAnnouncedFrameStallForSession = false
        clearActiveObstacleState(reason)
        performanceTracker.reset()
        val state = detector.state.value
        val initError = if (isDeterministicFailureState(state)) state.diagnosticDetails else null
        val infError = if (state is DetectorState.InferenceError) state.diagnosticDetails else null
        val arbState = speechEventArbitrator?.state?.value ?: SpeechArbitratorState()
        _yoloState.value = YoloDebugState(
            isReady = state is DetectorState.Ready,
            statusCode = state.statusCode,
            statusMessage = state.userStatusMessage,
            diagnosticDetails = state.diagnosticDetails,
            ttsStatus = "IDLE",
            ttsQueuedCount = 0,
            ttsActiveMessage = null,
            isInitializing = state is DetectorState.Uninitialized,
            initializationError = initError,
            currentInferenceError = infError,
            recoveryAttemptCount = detector.recoveryAttemptCount,
            isRecoveryExhausted = detector.isRecoveryExhausted,
            trackingDiagnostics = TrackingDiagnostics(
                lastResetReason = reason,
                leftZoneBoundary = decisionEngine.config.leftZoneBoundary,
                rightZoneBoundary = decisionEngine.config.rightZoneBoundary
            ),
            spatialConfig = currentSpatialConfigSnapshot(),
            announcementDiagnostics = arbState,
            performanceDiagnostics = PerformanceDiagnosticsSnapshot(
                bufferStats = detector.getBufferStats()
            )
        )
    }

    companion object {
        private const val TAG = "YoloFrameAnalyzer"

        private fun safeMonotonicMs(): Long = try {
            SystemClock.uptimeMillis()
        } catch (_: Throwable) {
            System.currentTimeMillis()
        }

        private fun computeReliableSensorAgeMs(frameTimestampNs: Long): Long? {
            if (frameTimestampNs <= 0L) return null
            return try {
                val ageMs = (SystemClock.elapsedRealtimeNanos() - frameTimestampNs) / 1_000_000L
                if (ageMs in 0L..10_000L) ageMs else null
            } catch (_: Throwable) {
                null
            }
        }
    }
}

