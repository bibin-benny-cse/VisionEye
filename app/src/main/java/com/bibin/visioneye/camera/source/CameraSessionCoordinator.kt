package com.bibin.visioneye.camera.source

import android.os.SystemClock
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.PerceptionHealthConfig
import com.bibin.visioneye.ai.PerceptionHealthEvaluator
import com.bibin.visioneye.ai.PerceptionHealthInput
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.ai.PerceptionHealthState
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.CameraSessionLifecycleState
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.FrameScheduler
import com.bibin.visioneye.camera.GlobalCameraState
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.frame.BoundedPipelineMetrics
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.LatestFrameAnalysisRunner
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.DirectUvcBridge
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcResolution
import com.bibin.visioneye.camera.uvc.UvcSessionState
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechInterruptionPolicy
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Single authoritative session coordinator for VisionEye camera acquisition.
 *
 * Replaces mode-specific mobility camera ownership with one unified global preference
 * ([GlobalCameraPreferencesRepository]), explicit [ActiveCameraConsumer] routing, strict
 * single-backend mutual exclusion (Phone CameraX vs Direct UVC), automatic per-consumer UVC
 * resolution policy ([UvcAutomaticResolutionPolicy]), preserved M1.1 generation protections,
 * and isolated temporary developer-diagnostic overrides.
 */
class CameraSessionCoordinator(
    private val directUvcBridge: DirectUvcBridge,
    private val preferences: GlobalCameraPreferencesRepository,
    private val objectDetector: ObjectDetector,
    val yoloAnalyzer: YoloFrameAnalyzer,
    analysisExecutor: Executor,
    targetAnalysisFps: Double = 5.0,
    private val speechController: SpeechController? = null,
    private val elapsedTimeProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val healthConfig: PerceptionHealthConfig = PerceptionHealthConfig(),
    private val getCameraXState: () -> CameraState = { CameraState.Idle },
    private val getCameraXFrameDiagnostics: () -> FrameAnalysisDiagnostics = { FrameAnalysisDiagnostics() },
    private val getUsbSnapshot: () -> UsbHostDiagnosticSnapshot = { UsbHostDiagnosticSnapshot() },
    private val onBindPhoneCameraX: () -> Unit = {},
    private val onReleasePhoneCameraX: (targetState: CameraState) -> Unit = {},
    private val onAttachConsumerAnalyzer: (ActiveCameraConsumer) -> Unit = {},
    private val onClearFrameAnalyzers: () -> Unit = {},
    private val onStartUsbHostMonitoring: () -> Unit = {},
    private val onStopUsbHostMonitoring: () -> Unit = {},
    private val onRefreshUsbHostSnapshot: () -> Unit = {},
    private val onUpdateHealthTicker: () -> Unit = {}
) {

    private val lifecycleLock = Any()

    private val _perceptionHealth = MutableStateFlow(PerceptionHealthSnapshot())
    val perceptionHealth: StateFlow<PerceptionHealthSnapshot> = _perceptionHealth.asStateFlow()

    val uvcState: StateFlow<UvcDiagnosticState> = directUvcBridge.uvcState

    private val _globalCameraState = MutableStateFlow(
        GlobalCameraState(selectedSource = preferences.preferredSource.value)
    )
    val globalCameraState: StateFlow<GlobalCameraState> = _globalCameraState.asStateFlow()

    val uvcAnalysisRunner = LatestFrameAnalysisRunner(
        executor = analysisExecutor,
        scheduler = FrameScheduler(targetFps = targetAnalysisFps),
        clockMs = elapsedTimeProvider,
        onSessionReset = {
            yoloAnalyzer.invalidateGeneration(
                reEnable = lastAttachedUvcDetectionEnabled,
                reason = "Direct UVC session reset"
            )
            refreshStates()
        },
        onAnalyzeFrame = { frame, analysisGeneration, isGenerationCurrent ->
            yoloAnalyzer.analyzeFrame(
                frame = frame,
                capturedGeneration = analysisGeneration,
                shouldPublishResult = isGenerationCurrent
            )
        }
    )

    val uvcPipelineMetrics: StateFlow<BoundedPipelineMetrics> = uvcAnalysisRunner.metrics

    @Volatile
    var activeConsumer: ActiveCameraConsumer = ActiveCameraConsumer.NONE
        private set

    @Volatile
    var isHomeMonitoringActive: Boolean = false
        private set

    @Volatile
    var isPausedByUser: Boolean = false
        private set

    @Volatile
    private var suspendedForBackground: Boolean = false

    @Volatile
    private var isDiagnosticSessionActive: Boolean = false

    @Volatile
    private var diagnosticOverrideSource: CameraSourceType? = null

    @Volatile
    private var isDiagnosticCameraXDetectionEnabled: Boolean = false

    @Volatile
    private var isDiagnosticUvcDetectionEnabled: Boolean = false

    @Volatile
    private var lastAttachedUvcSessionId: Long = 0L

    @Volatile
    private var lastAttachedUvcDetectionEnabled: Boolean = false

    @Volatile
    private var disconnectSpeechSentForEpisode: Boolean = false

    @Volatile
    private var reconnectAnnouncementPending: Boolean = false

    @Volatile
    private var lastObservedUvcSessionState: UvcSessionState = UvcSessionState.IDLE

    @Volatile
    private var pipelineActivatedElapsedMs: Long = elapsedTimeProvider()

    val isHealthTickerNeeded: Boolean
        get() = (activeConsumer.requiresCamera &&
            activeConsumer != ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS &&
            !isPausedByUser &&
            !suspendedForBackground &&
            isConsumerSelectedSourceSupported(activeConsumer)) ||
            isDiagnosticSessionActive ||
            (diagnosticOverrideSource == CameraSourceType.DIRECT_UVC &&
                directUvcBridge.uvcState.value.sessionState.isConnectingOrActive)

    fun startHomeUsbMonitoring() = synchronized(lifecycleLock) {
        isHomeMonitoringActive = true
        onStartUsbHostMonitoring()
        directUvcBridge.startMonitoring()
        onRefreshUsbHostSnapshot()
        directUvcBridge.refreshDevices()
        refreshStates()
    }

    fun stopHomeUsbMonitoring() = synchronized(lifecycleLock) {
        isHomeMonitoringActive = false
        if (!activeConsumer.requiresCamera && !isDiagnosticSessionActive) {
            directUvcBridge.stopMonitoring()
            onStopUsbHostMonitoring()
        }
        refreshStates()
    }

    /**
     * Toggles the single global camera preference on Home without starting camera acquisition
     * or AI inference. Speaks the new selection once.
     */
    fun toggleGlobalCameraSource(): GlobalCameraSource {
        val next: GlobalCameraSource
        val webcamConnected: Boolean
        synchronized(lifecycleLock) {
            onRefreshUsbHostSnapshot()
            directUvcBridge.refreshDevices()
            next = preferences.togglePreferredSource()
            webcamConnected = computeIsUsbWebcamAttached()
            refreshStates()
        }

        val message = when (next) {
            GlobalCameraSource.PHONE_CAMERA -> "Phone camera selected."
            GlobalCameraSource.USB_WEBCAM -> if (webcamConnected) {
                "USB webcam selected."
            } else {
                "USB webcam selected. Camera not connected."
            }
        }
        speechController?.submit(
            SpeechEvent(
                message = message,
                source = SpeechSource.SYSTEM,
                priority = SpeechPriority.NORMAL,
                interruptionPolicy = SpeechInterruptionPolicy.PREEMPT_LOWER,
                isIntentionalRepeat = true,
                deduplicationKey = "global_camera_source_toggle"
            )
        )
        return next
    }

    fun startConsumer(consumer: ActiveCameraConsumer) = synchronized(lifecycleLock) {
        isDiagnosticSessionActive = false
        diagnosticOverrideSource = null
        isDiagnosticCameraXDetectionEnabled = false
        isDiagnosticUvcDetectionEnabled = false

        val consumerChanged = activeConsumer != consumer
        activeConsumer = consumer
        if (consumerChanged) {
            isPausedByUser = false
            suspendedForBackground = false
            disconnectSpeechSentForEpisode = false
            reconnectAnnouncementPending = false
        }

        if (!consumer.requiresCamera) {
            stopActiveAcquisitionLocked(clearPause = true, reason = "Non-camera mode")
            return@synchronized
        }

        if (isPausedByUser) {
            invalidateAnalysisGenerationLocked(reEnable = false, reason = "Paused by user")
            refreshStates()
            onUpdateHealthTicker()
            return@synchronized
        }

        activateCurrentConsumerLocked()
    }

    fun stopConsumer() = synchronized(lifecycleLock) {
        activeConsumer = ActiveCameraConsumer.NONE
        stopActiveAcquisitionLocked(clearPause = true, reason = "Camera consumer stopped")
        if (!isHomeMonitoringActive && !isDiagnosticSessionActive) {
            directUvcBridge.stopMonitoring()
            onStopUsbHostMonitoring()
        }
        refreshStates()
        onUpdateHealthTicker()
    }

    fun pauseAssistance() = synchronized(lifecycleLock) {
        if (!activeConsumer.requiresCamera || activeConsumer == ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS) {
            return@synchronized
        }
        isPausedByUser = true
        suspendedForBackground = false
        stopActiveAcquisitionLocked(clearPause = false, reason = "Paused by user")
        refreshStates()
        onUpdateHealthTicker()
    }

    fun resumeAssistance() = synchronized(lifecycleLock) {
        if (!activeConsumer.requiresCamera || activeConsumer == ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS) {
            return@synchronized
        }
        isPausedByUser = false
        suspendedForBackground = false
        objectDetector.recoverFromTransientError()
        activateCurrentConsumerLocked()
    }

    fun handleAppBackgroundStop() = synchronized(lifecycleLock) {
        val uvcSession = directUvcBridge.uvcState.value.sessionState
        if (activeConsumer.requiresCamera &&
            activeConsumer != ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS &&
            !isPausedByUser &&
            uvcSession != UvcSessionState.WAITING_USB_PERMISSION
        ) {
            suspendedForBackground = true
            stopActiveAcquisitionLocked(clearPause = false, reason = "Suspended on app background")
            refreshStates()
            onUpdateHealthTicker()
        }
    }

    fun handleAppForegroundStart() = synchronized(lifecycleLock) {
        if (suspendedForBackground && !isPausedByUser && activeConsumer.requiresCamera) {
            suspendedForBackground = false
            objectDetector.recoverFromTransientError()
            activateCurrentConsumerLocked()
        }
    }

    fun retryCamera() = synchronized(lifecycleLock) {
        if (!activeConsumer.requiresCamera) return@synchronized
        if (!isConsumerSelectedSourceSupported(activeConsumer)) {
            refreshStates()
            return@synchronized
        }
        isPausedByUser = false
        suspendedForBackground = false
        disconnectSpeechSentForEpisode = false
        objectDetector.recoverFromTransientError()

        if (preferences.preferredSource.value == GlobalCameraSource.USB_WEBCAM) {
            onStartUsbHostMonitoring()
            directUvcBridge.startMonitoring()
            directUvcBridge.refreshDevices()
            val targetRes = UvcAutomaticResolutionPolicy.resolveForConsumer(
                consumer = activeConsumer,
                supportedResolutions = directUvcBridge.uvcState.value.supportedResolutions
            )
            directUvcBridge.setRequestedResolution(targetRes)
            directUvcBridge.retryConnection()
            onUpdateHealthTicker()
            refreshStates()
        } else {
            activateCurrentConsumerLocked()
        }
    }

    fun requestUsbPermission(): Boolean = synchronized(lifecycleLock) {
        if (!directUvcBridge.uvcState.value.isSupportedInBuild) return@synchronized false
        onStartUsbHostMonitoring()
        directUvcBridge.startMonitoring()
        return@synchronized directUvcBridge.requestUsbPermission()
    }

    fun onModeChanged(newMode: VisionMode, isEnrollmentActive: Boolean) = synchronized(lifecycleLock) {
        if (isEnrollmentActive || isDiagnosticSessionActive) {
            return@synchronized
        }
        val mappedConsumer = consumerForMode(newMode)
        if (!mappedConsumer.requiresCamera) {
            activeConsumer = ActiveCameraConsumer.NONE
            stopActiveAcquisitionLocked(clearPause = true, reason = "Exited camera mode to $newMode")
            if (!isHomeMonitoringActive) {
                directUvcBridge.stopMonitoring()
                onStopUsbHostMonitoring()
            }
            refreshStates()
            onUpdateHealthTicker()
            return@synchronized
        }

        if (activeConsumer.requiresCamera && activeConsumer != mappedConsumer) {
            startConsumer(mappedConsumer)
        } else if (activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
            !isPausedByUser &&
            preferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA
        ) {
            onAttachConsumerAnalyzer(ActiveCameraConsumer.OBSTACLE_DETECTION)
            invalidateAnalysisGenerationLocked(reEnable = true, reason = "Mode switched to NAVIGATE")
            refreshStates()
        } else {
            refreshStates()
        }
    }

    fun setDiagnosticSessionFlags(
        isDiagnosticActive: Boolean,
        overrideSource: CameraSourceType?,
        cameraXDetectionRequested: Boolean,
        uvcDetectionRequested: Boolean
    ) = synchronized(lifecycleLock) {
        isDiagnosticSessionActive = isDiagnosticActive
        diagnosticOverrideSource = overrideSource
        isDiagnosticCameraXDetectionEnabled = cameraXDetectionRequested
        isDiagnosticUvcDetectionEnabled = uvcDetectionRequested
        if (isDiagnosticActive) {
            activeConsumer = ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS
        } else if (activeConsumer == ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS) {
            activeConsumer = ActiveCameraConsumer.NONE
        }
        onUpdateHealthTicker()
        refreshStates()
    }

    fun invalidateMobilityPerception(
        reEnable: Boolean,
        reason: String?,
        disableUvcRunner: Boolean = true
    ): Long = synchronized(lifecycleLock) {
        return@synchronized invalidateAnalysisGenerationLocked(
            reEnable = reEnable,
            reason = reason,
            disableUvcRunner = disableUvcRunner
        )
    }

    fun attachDirectUvcSession(
        sessionId: Long,
        isStreaming: Boolean,
        isDetectionEnabled: Boolean
    ): Boolean = synchronized(lifecycleLock) {
        return@synchronized attachDirectUvcSessionLocked(
            sessionId = sessionId,
            isStreaming = isStreaming,
            isDetectionEnabled = isDetectionEnabled
        )
    }

    fun submitDirectUvcFrame(frame: CameraFrame) {
        uvcAnalysisRunner.submit(frame)
    }

    fun onYoloEvaluationUpdated() = synchronized(lifecycleLock) {
        val yolo = yoloAnalyzer.yoloState.value
        val uvc = directUvcBridge.uvcState.value
        if (reconnectAnnouncementPending &&
            activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
            !isPausedByUser &&
            !suspendedForBackground &&
            !isDiagnosticSessionActive &&
            preferences.preferredSource.value == GlobalCameraSource.USB_WEBCAM &&
            uvc.sessionState.isLiveVideoActive &&
            yolo.lastValidInferenceElapsedMs > 0L &&
            yolo.analysisGeneration == yoloAnalyzer.currentGeneration()
        ) {
            reconnectAnnouncementPending = false
            disconnectSpeechSentForEpisode = false
            speechController?.submit(
                SpeechEvent(
                    message = "USB camera connected. Assistance active.",
                    source = SpeechSource.SYSTEM,
                    priority = SpeechPriority.NORMAL,
                    interruptionPolicy = SpeechInterruptionPolicy.PREEMPT_LOWER,
                    mode = VisionMode.NAVIGATE,
                    deduplicationKey = "usb_webcam_reconnected"
                )
            )
        }
        refreshStates()
    }

    fun onUvcStateChanged(uvcSnap: UvcDiagnosticState) = synchronized(lifecycleLock) {
        val prevSessionState = lastObservedUvcSessionState
        lastObservedUvcSessionState = uvcSnap.sessionState

        val inDiagnosticUvc = isDiagnosticSessionActive && diagnosticOverrideSource == CameraSourceType.DIRECT_UVC
        val inNormalUvcConsumer = activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
            !isDiagnosticSessionActive &&
            !isPausedByUser &&
            !suspendedForBackground &&
            preferences.preferredSource.value == GlobalCameraSource.USB_WEBCAM

        if (inDiagnosticUvc) {
            if (!uvcSnap.sessionState.isLiveVideoActive || !isDiagnosticUvcDetectionEnabled) {
                directUvcBridge.setFrameConsumer(null)
                attachDirectUvcSessionLocked(uvcSnap.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
            } else {
                directUvcBridge.setFrameConsumer { frame -> submitDirectUvcFrame(frame) }
                attachDirectUvcSessionLocked(uvcSnap.sessionGeneration, isStreaming = true, isDetectionEnabled = true)
            }
        } else if (inNormalUvcConsumer) {
            when (uvcSnap.sessionState) {
                UvcSessionState.STREAMING -> {
                    if (uvcSnap.isStreamStalled) {
                        directUvcBridge.setFrameConsumer(null)
                        attachDirectUvcSessionLocked(uvcSnap.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
                    } else if (uvcSnap.sessionGeneration > 0L) {
                        if (prevSessionState != UvcSessionState.STREAMING) {
                            objectDetector.recoverFromTransientError()
                        }
                        directUvcBridge.setFrameConsumer { frame -> submitDirectUvcFrame(frame) }
                        attachDirectUvcSessionLocked(uvcSnap.sessionGeneration, isStreaming = true, isDetectionEnabled = true)
                    }
                }
                UvcSessionState.DISCONNECTED,
                UvcSessionState.ERROR -> {
                    directUvcBridge.setFrameConsumer(null)
                    invalidateAnalysisGenerationLocked(
                        reEnable = false,
                        reason = uvcSnap.lastError ?: "USB webcam disconnected"
                    )
                    if (uvcSnap.sessionState == UvcSessionState.DISCONNECTED || uvcSnap.isStreamStalled) {
                        reconnectAnnouncementPending = true
                        if (!disconnectSpeechSentForEpisode) {
                            disconnectSpeechSentForEpisode = true
                            speechController?.submit(
                                SpeechEvent(
                                    message = "USB camera disconnected. Assistance unavailable.",
                                    source = SpeechSource.SYSTEM,
                                    priority = SpeechPriority.HIGH,
                                    interruptionPolicy = SpeechInterruptionPolicy.PREEMPT_LOWER,
                                    mode = VisionMode.NAVIGATE,
                                    deduplicationKey = "usb_webcam_disconnected"
                                )
                            )
                        }
                    }
                }
                else -> {
                    directUvcBridge.setFrameConsumer(null)
                    if (lastAttachedUvcDetectionEnabled || lastAttachedUvcSessionId != 0L) {
                        attachDirectUvcSessionLocked(uvcSnap.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
                    }
                }
            }
        }

        onUpdateHealthTicker()
        refreshStates()
    }

    fun onUsbSnapshotUpdated() = synchronized(lifecycleLock) {
        refreshStates()
    }

    fun refreshStates() {
        refreshPerceptionHealth()
        refreshGlobalCameraStateLocked()
    }

    fun refreshPerceptionHealth() {
        val yolo = yoloAnalyzer.yoloState.value
        val uvc = directUvcBridge.uvcState.value
        val isNormalUvcPath = !isDiagnosticSessionActive &&
            activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
            preferences.preferredSource.value == GlobalCameraSource.USB_WEBCAM
        val isUvcPath = (isDiagnosticSessionActive && diagnosticOverrideSource == CameraSourceType.DIRECT_UVC) ||
            isNormalUvcPath ||
            lastAttachedUvcSessionId > 0L

        val input = if (isUvcPath) {
            val isEnabled = when {
                isDiagnosticSessionActive -> isDiagnosticUvcDetectionEnabled && lastAttachedUvcDetectionEnabled
                isPausedByUser || suspendedForBackground || activeConsumer != ActiveCameraConsumer.OBSTACLE_DETECTION -> false
                else -> lastAttachedUvcDetectionEnabled ||
                    uvc.sessionState == UvcSessionState.WAITING_USB_PERMISSION ||
                    uvc.sessionState == UvcSessionState.PERMISSION_REQUIRED ||
                    uvc.sessionState == UvcSessionState.CONNECTING ||
                    uvc.sessionState == UvcSessionState.WAITING_FOR_FIRST_FRAME ||
                    uvc.sessionState == UvcSessionState.DISCONNECTED ||
                    uvc.sessionState == UvcSessionState.ERROR ||
                    uvc.sessionState == UvcSessionState.STREAMING ||
                    uvc.sessionState == UvcSessionState.IDLE
            }
            val isInitializing = uvc.sessionState == UvcSessionState.WAITING_USB_PERMISSION ||
                uvc.sessionState == UvcSessionState.CONNECTING ||
                uvc.sessionState == UvcSessionState.WAITING_FOR_FIRST_FRAME
            val isAvailable = uvc.sessionState == UvcSessionState.STREAMING && !uvc.isStreamStalled
            val unavailableReason = uvc.lastError
                ?: if (uvc.isStreamStalled) "USB webcam stream stalled" else uvc.statusMessage
            PerceptionHealthInput(
                isPipelineEnabled = isEnabled,
                isCameraInitializing = isInitializing,
                isCameraAvailable = isAvailable,
                cameraUnavailableReason = unavailableReason,
                detectorState = objectDetector.state.value,
                analysisGeneration = yolo.analysisGeneration,
                sessionActivatedElapsedMs = pipelineActivatedElapsedMs,
                lastFrameElapsedMs = uvc.frameMetadata.lastValidFrameElapsedMs,
                lastValidInferenceElapsedMs = yolo.lastValidInferenceElapsedMs.takeIf { it > 0L },
                lastInferenceDurationMs = yolo.inferenceTimeMs,
                consecutiveInferenceErrors = yolo.consecutiveErrors,
                latestInferenceError = yolo.diagnosticDetails,
                lastDetectionCount = yolo.detections.size,
                nowElapsedMs = elapsedTimeProvider()
            )
        } else {
            val camState = getCameraXState()
            val frameDiag = getCameraXFrameDiagnostics()
            val isEnabled = when {
                isDiagnosticSessionActive -> isDiagnosticCameraXDetectionEnabled
                isPausedByUser || suspendedForBackground -> false
                else -> activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
                    preferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA
            }
            val unavailableReason = when (camState) {
                is CameraState.Error -> camState.message
                is CameraState.PermissionRequired -> "Camera permission required"
                is CameraState.Paused -> "Camera paused"
                is CameraState.Idle -> "Camera stopped"
                CameraState.Initializing -> "Starting camera"
                CameraState.Streaming -> null
            }
            PerceptionHealthInput(
                isPipelineEnabled = isEnabled,
                isCameraInitializing = camState is CameraState.Initializing,
                isCameraAvailable = camState is CameraState.Streaming,
                cameraUnavailableReason = unavailableReason,
                detectorState = objectDetector.state.value,
                analysisGeneration = yolo.analysisGeneration,
                sessionActivatedElapsedMs = pipelineActivatedElapsedMs,
                lastFrameElapsedMs = frameDiag.lastFrameElapsedMs.takeIf { it > 0L },
                lastValidInferenceElapsedMs = yolo.lastValidInferenceElapsedMs.takeIf { it > 0L },
                lastInferenceDurationMs = yolo.inferenceTimeMs,
                consecutiveInferenceErrors = yolo.consecutiveErrors,
                latestInferenceError = yolo.diagnosticDetails,
                lastDetectionCount = yolo.detections.size,
                nowElapsedMs = elapsedTimeProvider()
            )
        }
        val previousHealth = _perceptionHealth.value
        val nextHealth = PerceptionHealthEvaluator.evaluate(input, healthConfig)
        _perceptionHealth.value = nextHealth
        if (nextHealth.state == PerceptionHealthState.STALE &&
            previousHealth.state != PerceptionHealthState.STALE
        ) {
            val newGen = yoloAnalyzer.clearObsoleteHazards(nextHealth.reason)
            if (lastAttachedUvcSessionId > 0L) {
                uvcAnalysisRunner.updateAnalysisGeneration(newGen)
            }
        }
    }

    private fun activateCurrentConsumerLocked() {
        val selected = preferences.preferredSource.value

        // Step 1-5: Invalidate previous analysis, stop admitting frames, cancel mode speech, stop old backends
        invalidateAnalysisGenerationLocked(reEnable = false, reason = "Switching to ${activeConsumer.displayLabel}")
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        onClearFrameAnalyzers()
        onReleasePhoneCameraX(CameraState.Idle)
        objectDetector.recoverFromTransientError()

        // Step 6: Respect global selected camera without silent fallback when unsupported
        if (!isConsumerSelectedSourceSupported(activeConsumer)) {
            refreshStates()
            onUpdateHealthTicker()
            return
        }

        // Step 7-9: Attach active consumer & start the selected backend
        if (selected == GlobalCameraSource.PHONE_CAMERA) {
            onAttachConsumerAnalyzer(activeConsumer)
            val enableYolo = activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION
            invalidateAnalysisGenerationLocked(
                reEnable = enableYolo,
                reason = "Starting ${activeConsumer.displayLabel} with Phone camera"
            )
            onBindPhoneCameraX()
        } else {
            onStartUsbHostMonitoring()
            directUvcBridge.startMonitoring()
            val targetResolution = UvcAutomaticResolutionPolicy.resolveForConsumer(
                consumer = activeConsumer,
                supportedResolutions = directUvcBridge.uvcState.value.supportedResolutions
            )
            directUvcBridge.startPreview(targetResolution)
        }
        onUpdateHealthTicker()
        refreshStates()
    }

    private fun stopActiveAcquisitionLocked(clearPause: Boolean, reason: String) {
        if (clearPause) {
            isPausedByUser = false
            suspendedForBackground = false
        }
        reconnectAnnouncementPending = false
        disconnectSpeechSentForEpisode = false
        invalidateAnalysisGenerationLocked(reEnable = false, reason = reason)
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        onClearFrameAnalyzers()
        onReleasePhoneCameraX(if (isPausedByUser) CameraState.Paused else CameraState.Idle)
    }

    private fun invalidateAnalysisGenerationLocked(
        reEnable: Boolean,
        reason: String?,
        disableUvcRunner: Boolean = true
    ): Long {
        if (reEnable) {
            pipelineActivatedElapsedMs = elapsedTimeProvider()
        }
        val newGen = yoloAnalyzer.invalidateGeneration(reEnable = reEnable, reason = reason)
        if (disableUvcRunner) {
            lastAttachedUvcSessionId = 0L
            lastAttachedUvcDetectionEnabled = false
            uvcAnalysisRunner.configure(
                sessionId = 0L,
                isEnabled = false,
                resetDetectionsOnStop = false,
                explicitAnalysisGeneration = newGen
            )
        }
        return newGen
    }

    private fun attachDirectUvcSessionLocked(
        sessionId: Long,
        isStreaming: Boolean,
        isDetectionEnabled: Boolean
    ): Boolean {
        val normalizedSessionId = if (isStreaming && sessionId > 0L) sessionId else 0L
        val active = isStreaming && isDetectionEnabled && normalizedSessionId > 0L
        val changed = normalizedSessionId != lastAttachedUvcSessionId || active != lastAttachedUvcDetectionEnabled
        if (changed) {
            lastAttachedUvcSessionId = normalizedSessionId
            lastAttachedUvcDetectionEnabled = active
            if (active) {
                pipelineActivatedElapsedMs = elapsedTimeProvider()
            }
            val newGen = yoloAnalyzer.invalidateGeneration(
                reEnable = active,
                reason = if (active) {
                    "Direct UVC object detection active (session=$normalizedSessionId)"
                } else {
                    "Direct UVC object detection inactive"
                }
            )
            uvcAnalysisRunner.configure(
                sessionId = normalizedSessionId,
                isEnabled = active,
                resetDetectionsOnStop = false,
                explicitAnalysisGeneration = newGen
            )
        }
        return active && changed
    }

    private fun refreshGlobalCameraStateLocked() {
        val selected = preferences.preferredSource.value
        val uvc = directUvcBridge.uvcState.value
        val usb = getUsbSnapshot()
        val camState = getCameraXState()
        val health = _perceptionHealth.value
        val attached = computeIsUsbWebcamAttached()
        val webcamName = uvc.activeDevice?.displayName
            ?: usb.devices.firstOrNull { it.hasVideoClassInterface }?.productName

        val lifecycleState: CameraSessionLifecycleState
        val activeSource: GlobalCameraSource?
        val lastErr: String?

        when {
            !activeConsumer.requiresCamera -> {
                lifecycleState = CameraSessionLifecycleState.IDLE
                activeSource = null
                lastErr = null
            }
            isPausedByUser || suspendedForBackground -> {
                lifecycleState = CameraSessionLifecycleState.PAUSED
                activeSource = null
                lastErr = null
            }
            !isConsumerSelectedSourceSupported(activeConsumer) && !isDiagnosticSessionActive -> {
                lifecycleState = CameraSessionLifecycleState.UNSUPPORTED_SOURCE
                activeSource = null
                lastErr = null
            }
            selected == GlobalCameraSource.USB_WEBCAM && activeConsumer != ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS -> {
                when (uvc.sessionState) {
                    UvcSessionState.STREAMING -> if (uvc.isStreamStalled) {
                        lifecycleState = CameraSessionLifecycleState.UNAVAILABLE
                        activeSource = null
                        lastErr = uvc.lastError
                    } else if (activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
                        health.state == PerceptionHealthState.ERROR
                    ) {
                        lifecycleState = CameraSessionLifecycleState.ERROR
                        activeSource = GlobalCameraSource.USB_WEBCAM
                        lastErr = health.reason
                    } else if (activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION &&
                        (health.state == PerceptionHealthState.WAITING_FOR_FRAMES ||
                            health.state == PerceptionHealthState.INITIALIZING)
                    ) {
                        lifecycleState = CameraSessionLifecycleState.WAITING_FOR_FRAMES
                        activeSource = GlobalCameraSource.USB_WEBCAM
                        lastErr = null
                    } else {
                        lifecycleState = CameraSessionLifecycleState.ACTIVE
                        activeSource = GlobalCameraSource.USB_WEBCAM
                        lastErr = null
                    }
                    UvcSessionState.WAITING_FOR_FIRST_FRAME -> {
                        lifecycleState = CameraSessionLifecycleState.WAITING_FOR_FRAMES
                        activeSource = GlobalCameraSource.USB_WEBCAM
                        lastErr = null
                    }
                    UvcSessionState.CONNECTING,
                    UvcSessionState.DEVICE_DETECTED -> {
                        lifecycleState = CameraSessionLifecycleState.INITIALIZING
                        activeSource = null
                        lastErr = null
                    }
                    UvcSessionState.WAITING_USB_PERMISSION,
                    UvcSessionState.PERMISSION_REQUIRED -> {
                        lifecycleState = CameraSessionLifecycleState.WAITING_FOR_PERMISSION
                        activeSource = null
                        lastErr = uvc.lastError
                    }
                    UvcSessionState.DISCONNECTED,
                    UvcSessionState.UNSUPPORTED_IN_BUILD -> {
                        lifecycleState = CameraSessionLifecycleState.UNAVAILABLE
                        activeSource = null
                        lastErr = uvc.lastError
                    }
                    UvcSessionState.ERROR -> {
                        lifecycleState = CameraSessionLifecycleState.ERROR
                        activeSource = null
                        lastErr = uvc.lastError
                    }
                    UvcSessionState.IDLE -> {
                        lifecycleState = if (attached) {
                            CameraSessionLifecycleState.INITIALIZING
                        } else {
                            CameraSessionLifecycleState.UNAVAILABLE
                        }
                        activeSource = null
                        lastErr = null
                    }
                }
            }
            else -> {
                when (camState) {
                    is CameraState.Streaming -> {
                        val isNav = activeConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION
                        lifecycleState = when {
                            isNav && health.state == PerceptionHealthState.ERROR -> CameraSessionLifecycleState.ERROR
                            isNav && (health.state == PerceptionHealthState.WAITING_FOR_FRAMES ||
                                health.state == PerceptionHealthState.INITIALIZING) -> CameraSessionLifecycleState.WAITING_FOR_FRAMES
                            isNav && health.state == PerceptionHealthState.STALE -> CameraSessionLifecycleState.UNAVAILABLE
                            else -> CameraSessionLifecycleState.ACTIVE
                        }
                        activeSource = GlobalCameraSource.PHONE_CAMERA
                        lastErr = if (lifecycleState == CameraSessionLifecycleState.ERROR) health.reason else null
                    }
                    CameraState.Initializing -> {
                        lifecycleState = CameraSessionLifecycleState.INITIALIZING
                        activeSource = null
                        lastErr = null
                    }
                    is CameraState.PermissionRequired -> {
                        lifecycleState = CameraSessionLifecycleState.WAITING_FOR_PERMISSION
                        activeSource = null
                        lastErr = "Camera permission needed"
                    }
                    CameraState.Paused -> {
                        lifecycleState = CameraSessionLifecycleState.PAUSED
                        activeSource = null
                        lastErr = null
                    }
                    is CameraState.Error -> {
                        lifecycleState = CameraSessionLifecycleState.ERROR
                        activeSource = null
                        lastErr = camState.message
                    }
                    CameraState.Idle -> {
                        lifecycleState = CameraSessionLifecycleState.IDLE
                        activeSource = null
                        lastErr = null
                    }
                }
            }
        }

        val userMessage = when {
            lifecycleState == CameraSessionLifecycleState.ERROR &&
                objectDetector.state.value is DetectorState.InferenceError ->
                "Unable to process image"
            else -> lifecycleState.userStatusMessage
        }

        _globalCameraState.value = GlobalCameraState(
            selectedSource = selected,
            activeSource = activeSource,
            activeConsumer = activeConsumer,
            lifecycleState = lifecycleState,
            userStatusMessage = userMessage,
            isPausedByUser = isPausedByUser,
            isUsbWebcamAttached = attached,
            attachedWebcamName = webcamName,
            availableWebcams = uvc.availableDevices,
            hasCameraPermission = usb.hasCameraPermission,
            hasUsbPermission = uvc.hasUsbPermission,
            diagnosticOverrideSource = diagnosticOverrideSource,
            lastError = lastErr
        )
    }

    private fun computeIsUsbWebcamAttached(): Boolean {
        val uvc = directUvcBridge.uvcState.value
        val usb = getUsbSnapshot()
        return uvc.activeDevice != null || usb.hasVideoClassDevice || uvc.availableDevices.isNotEmpty()
    }

    private fun isConsumerSelectedSourceSupported(consumer: ActiveCameraConsumer): Boolean {
        if (!consumer.requiresCamera) return true
        return preferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA || consumer.supportsDirectUvc
    }

    fun release() {
        uvcAnalysisRunner.shutdown()
    }

    companion object {
        fun consumerForMode(mode: VisionMode): ActiveCameraConsumer = when (mode) {
            VisionMode.NAVIGATE -> ActiveCameraConsumer.OBSTACLE_DETECTION
            VisionMode.READ -> ActiveCameraConsumer.READ_TEXT
            VisionMode.CURRENCY -> ActiveCameraConsumer.CURRENCY_RECOGNITION
            VisionMode.PEOPLE -> ActiveCameraConsumer.PEOPLE_RECOGNITION
            VisionMode.NAVIGATION,
            VisionMode.SOS -> ActiveCameraConsumer.NONE
        }
    }
}
