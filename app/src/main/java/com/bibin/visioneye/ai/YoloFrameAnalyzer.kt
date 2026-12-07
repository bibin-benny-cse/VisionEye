package com.bibin.visioneye.ai

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.bibin.visioneye.camera.CommonFrameAnalyzer
import com.bibin.visioneye.camera.FrameAnalyzer
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraXFrameAdapter
import com.bibin.visioneye.camera.frame.FrameProcessingTimings
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.fusion.decision.DecisionEngine
import com.bibin.visioneye.fusion.decision.DefaultDecisionEngine
import com.bibin.visioneye.speech.SpeechEventArbitrator
import com.bibin.visioneye.speech.DefaultSpeechEventArbitrator
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.toSpeechPriority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    val ttsActiveMessage: String? = null
)

/**
 * Connects the CameraX frame analysis pipeline to [ObjectDetector] and [DecisionEngine].
 *
 * Implements [FrameAnalyzer] to consume scheduled frames at the configured rate (~5 FPS),
 * offloaded to a background thread, arbitrates alerts via [decisionEngine], triggers
 * single-channel acoustic feedback via [speechEventArbitrator], and streams detection results to [yoloState].
 */
class YoloFrameAnalyzer(
    private val detector: ObjectDetector,
    val decisionEngine: DecisionEngine = DefaultDecisionEngine(),
    val speechController: SpeechController? = null,
    val speechEventArbitrator: SpeechEventArbitrator? = speechController?.let { DefaultSpeechEventArbitrator(it) }
) : FrameAnalyzer, CommonFrameAnalyzer {

    private val analysisLock = Any()
    private val _yoloState = MutableStateFlow(YoloDebugState())
    val yoloState: StateFlow<YoloDebugState> = _yoloState.asStateFlow()

    init {
        // Initialize detector when analyzer is created
        val success = detector.initialize()
        updateStatusFromDetectorState(success)
    }

    override fun analyze(imageProxy: ImageProxy) {
        val adapter = CameraXFrameAdapter(
            imageProxy = imageProxy,
            closeProxyOnRelease = false
        )
        try {
            analyzeFrame(adapter)
        } finally {
            adapter.release()
        }
    }

    override fun analyzeFrame(frame: CameraFrame) {
        analyzeFrame(frame) { true }
    }

    /**
     * Source-independent shared YOLO execution entry point used by both CameraX and Direct UVC.
     *
     * Checks [shouldPublishResult] before and after conversion/inference so stale detections and
     * obstacle speech never publish after camera stop, disconnect, or source switch.
     */
    fun analyzeFrame(
        frame: CameraFrame,
        shouldPublishResult: () -> Boolean
    ): FrameProcessingTimings = synchronized(analysisLock) {
        if (!shouldPublishResult()) {
            return FrameProcessingTimings(published = false)
        }
        val detectorState = detector.state.value
        if (detectorState !is DetectorState.Ready) {
            updateStatusFromDetectorState(false)
            return FrameProcessingTimings(
                published = false,
                errorMessage = detectorState.diagnosticDetails ?: detectorState.userStatusMessage
            )
        }

        val totalStart = SystemClock.uptimeMillis()
        try {
            val rotationDegrees = frame.metadata.rotationDegrees
            val conversionStart = SystemClock.uptimeMillis()
            val bitmap = frame.toBitmap()
            val conversionDurationMs = (SystemClock.uptimeMillis() - conversionStart).coerceAtLeast(0L)

            if (!shouldPublishResult()) {
                return FrameProcessingTimings(
                    published = false,
                    conversionDurationMs = conversionDurationMs
                )
            }

            val inferenceStart = SystemClock.uptimeMillis()
            val detections = detector.detect(bitmap, rotationDegrees)
            val inferenceDurationMs = (SystemClock.uptimeMillis() - inferenceStart).coerceAtLeast(0L)
            val totalDurationMs = (SystemClock.uptimeMillis() - totalStart).coerceAtLeast(0L)

            if (!shouldPublishResult()) {
                return FrameProcessingTimings(
                    published = false,
                    conversionDurationMs = conversionDurationMs,
                    inferenceDurationMs = inferenceDurationMs,
                    totalProcessingDurationMs = totalDurationMs
                )
            }

            // Execute rule-based context-aware decision engine with temporal stabilization
            val decisionResult = decisionEngine.process(detections)

            // Authoritative Single-Channel Speech Arbitrator:
            // Submit selected alerts sequentially to the arbitrator.
            // Duplicate active/pending alerts are ignored, and alerts speak one at a time.
            if (speechEventArbitrator != null) {
                val alertsToSubmit = if (decisionResult.newAlertEvents.isNotEmpty()) {
                    decisionResult.newAlertEvents
                } else if (decisionResult.newAlertEvent != null) {
                    listOf(decisionResult.newAlertEvent)
                } else {
                    emptyList()
                }
                speechEventArbitrator.submit(alertsToSubmit)
            } else {
                decisionResult.newAlertEvent?.let { newAlert ->
                    speechController?.submit(
                        SpeechEvent(
                            message = newAlert.message,
                            source = SpeechSource.OBSTACLE,
                            priority = newAlert.priority.toSpeechPriority(),
                            mode = VisionMode.NAVIGATE,
                            deduplicationKey = newAlert.deduplicationKey
                        )
                    )
                }
            }

            // Check if detector encountered an inference error
            val currentDetectorState = detector.state.value
            if (currentDetectorState is DetectorState.InferenceError) {
                _yoloState.value = YoloDebugState(
                    isReady = false,
                    statusCode = DetectorStatusCode.INFERENCE_ERROR,
                    statusMessage = currentDetectorState.userStatusMessage,
                    diagnosticDetails = currentDetectorState.diagnosticDetails,
                    inferenceTimeMs = totalDurationMs
                )
                return FrameProcessingTimings(
                    published = false,
                    conversionDurationMs = conversionDurationMs,
                    inferenceDurationMs = inferenceDurationMs,
                    totalProcessingDurationMs = totalDurationMs,
                    errorMessage = currentDetectorState.diagnosticDetails
                )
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
                lastInferenceTimestamp = System.currentTimeMillis(),
                selectedAlerts = decisionResult.selectedAlerts,
                suppressedAlertCount = decisionResult.suppressedCount,
                newAlertEvent = decisionResult.newAlertEvent,
                ttsStatus = currentTtsStatus,
                ttsQueuedCount = arbitratorQueued,
                ttsActiveMessage = arbitratorActiveMsg
            )
            return FrameProcessingTimings(
                published = true,
                conversionDurationMs = conversionDurationMs,
                inferenceDurationMs = inferenceDurationMs,
                totalProcessingDurationMs = totalDurationMs
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing YOLO frame analysis", t)
            val errMsg = t.localizedMessage ?: "Unknown analysis failure"
            if (shouldPublishResult()) {
                _yoloState.value = _yoloState.value.copy(
                    isReady = false,
                    statusCode = DetectorStatusCode.INFERENCE_ERROR,
                    statusMessage = "INFERENCE ERROR",
                    diagnosticDetails = errMsg
                )
            }
            return FrameProcessingTimings(
                published = false,
                totalProcessingDurationMs = (SystemClock.uptimeMillis() - totalStart).coerceAtLeast(0L),
                errorMessage = errMsg
            )
        }
    }

    private fun updateStatusFromDetectorState(initSuccess: Boolean) {
        val state = detector.state.value
        _yoloState.value = YoloDebugState(
            isReady = state is DetectorState.Ready,
            statusCode = state.statusCode,
            statusMessage = state.userStatusMessage,
            diagnosticDetails = state.diagnosticDetails
        )
    }

    /**
     * Resets detection output state when camera stops or mode changes.
     */
    fun reset() {
        decisionEngine.resetCooldowns()
        if (speechEventArbitrator != null) {
            speechEventArbitrator.clear(stopActiveSpeech = true)
        } else {
            speechController?.stopForSource(SpeechSource.OBSTACLE)
        }
        val state = detector.state.value
        _yoloState.value = YoloDebugState(
            isReady = state is DetectorState.Ready,
            statusCode = state.statusCode,
            statusMessage = state.userStatusMessage,
            diagnosticDetails = state.diagnosticDetails,
            ttsStatus = "IDLE",
            ttsQueuedCount = 0,
            ttsActiveMessage = null
        )
    }

    companion object {
        private const val TAG = "YoloFrameAnalyzer"
    }
}

