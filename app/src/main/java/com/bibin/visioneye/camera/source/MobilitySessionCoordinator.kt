package com.bibin.visioneye.camera.source

import android.os.SystemClock
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.PerceptionHealthConfig
import com.bibin.visioneye.ai.PerceptionHealthEvaluator
import com.bibin.visioneye.ai.PerceptionHealthInput
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.FrameScheduler
import com.bibin.visioneye.camera.MobilityCameraStatus
import com.bibin.visioneye.camera.MobilityCameraUiState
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
 * Single authoritative coordinator for Mobility Assistance ([VisionMode.NAVIGATE]) camera
 * source selection, Direct UVC vs Phone CameraX mutual exclusion, generation-safe YOLO
 * orchestration, pause/resume, USB disconnect/reconnect speech notifications, and live
 * [PerceptionHealthSnapshot] evaluation.
 *
 * Isolates all mobility state transitions from Android CameraX/MLKit View plumbing so the
 * complete production state machine can be verified deterministically in JVM unit tests.
 */
class MobilitySessionCoordinator(
    private val directUvcBridge: DirectUvcBridge,
    private val preferences: MobilityCameraPreferencesRepository,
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
    private val onAttachPhoneYoloAnalyzer: () -> Unit = {},
    private val onClearFrameAnalyzers: () -> Unit = {},
    private val onStartUsbHostMonitoring: () -> Unit = {},
    private val onStopUsbHostMonitoring: () -> Unit = {},
    private val onUpdateHealthTicker: () -> Unit = {}
) {

    private val _perceptionHealth = MutableStateFlow(PerceptionHealthSnapshot())
    val perceptionHealth: StateFlow<PerceptionHealthSnapshot> = _perceptionHealth.asStateFlow()

    val uvcState: StateFlow<UvcDiagnosticState> = directUvcBridge.uvcState

    private val _mobilityCameraState = MutableStateFlow(
        MobilityCameraUiState(
            preferredSource = preferences.preferredSource.value,
            requestedResolution = preferences.preferredUvcResolution.value
        )
    )
    val mobilityCameraState: StateFlow<MobilityCameraUiState> = _mobilityCameraState.asStateFlow()

    val uvcAnalysisRunner = LatestFrameAnalysisRunner(
        executor = analysisExecutor,
        scheduler = FrameScheduler(targetFps = targetAnalysisFps),
        clockMs = elapsedTimeProvider,
        onSessionReset = {
            yoloAnalyzer.invalidateGeneration(
                reEnable = lastAttachedUvcDetectionEnabled,
                reason = "Direct UVC session reset"
            )
            refreshPerceptionHealth()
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
    var currentActiveMode: VisionMode = VisionMode.NAVIGATE

    @Volatile
    var isEnrollmentActive: Boolean = false

    @Volatile
    var isMobilityAssistanceActive: Boolean = false
        private set

    @Volatile
    var isMobilityPaused: Boolean = false
        private set

    @Volatile
    private var isDiagnosticSessionActive: Boolean = false

    @Volatile
    private var isDirectUvcSelectedInDiagnostics: Boolean = false

    @Volatile
    private var isDiagnosticCameraXDetectionEnabled: Boolean = false

    @Volatile
    private var isDiagnosticUvcDetectionEnabled: Boolean = false

    @Volatile
    private var lastAttachedUvcSessionId: Long = 0L

    @Volatile
    private var lastAttachedUvcDetectionEnabled: Boolean = false

    @Volatile
    private var isUvcDisconnectSpeechSentForEpisode: Boolean = false

    @Volatile
    private var isUvcReconnectAnnouncementPending: Boolean = false

    @Volatile
    private var lastObservedUvcSessionState: UvcSessionState = UvcSessionState.IDLE

    @Volatile
    private var pipelineActivatedElapsedMs: Long = elapsedTimeProvider()

    val isHealthTickerNeeded: Boolean
        get() = (isMobilityAssistanceActive && !isMobilityPaused && currentActiveMode == VisionMode.NAVIGATE) ||
            isDiagnosticSessionActive ||
            (isDirectUvcSelectedInDiagnostics && directUvcBridge.uvcState.value.sessionState.isConnectingOrActive)

    fun startMobilityAssistance() {
        isDiagnosticSessionActive = false
        isDiagnosticCameraXDetectionEnabled = false
        isDiagnosticUvcDetectionEnabled = false
        isDirectUvcSelectedInDiagnostics = false
        isMobilityAssistanceActive = true
        objectDetector.recoverFromTransientError()

        onStartUsbHostMonitoring()
        directUvcBridge.startMonitoring()

        if (isMobilityPaused) {
            invalidateMobilityPerception(reEnable = false, reason = "Obstacle detection paused")
            onUpdateHealthTicker()
            refreshMobilityCameraState()
            return
        }

        when (preferences.preferredSource.value) {
            MobilityCameraSourcePreference.PHONE_CAMERA -> activatePhoneCameraForMobility()
            MobilityCameraSourcePreference.USB_WEBCAM -> activateUsbWebcamForMobility()
        }
    }

    fun stopMobilityAssistance() {
        isMobilityAssistanceActive = false
        isMobilityPaused = false
        isUvcDisconnectSpeechSentForEpisode = false
        isUvcReconnectAnnouncementPending = false
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        directUvcBridge.stopMonitoring()
        onStopUsbHostMonitoring()
        invalidateMobilityPerception(reEnable = false, reason = "Obstacle detection stopped")
        onReleasePhoneCameraX(CameraState.Idle)
        onUpdateHealthTicker()
        refreshMobilityCameraState()
    }

    fun pauseMobilityAssistance() {
        if (!isMobilityAssistanceActive && currentActiveMode != VisionMode.NAVIGATE) return
        isMobilityPaused = true
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        onClearFrameAnalyzers()
        onReleasePhoneCameraX(CameraState.Paused)
        invalidateMobilityPerception(reEnable = false, reason = "Obstacle detection paused")
        onUpdateHealthTicker()
        refreshMobilityCameraState()
    }

    fun resumeMobilityAssistance() {
        isMobilityPaused = false
        isMobilityAssistanceActive = true
        objectDetector.recoverFromTransientError()
        when (preferences.preferredSource.value) {
            MobilityCameraSourcePreference.PHONE_CAMERA -> activatePhoneCameraForMobility()
            MobilityCameraSourcePreference.USB_WEBCAM -> {
                onStartUsbHostMonitoring()
                directUvcBridge.startMonitoring()
                activateUsbWebcamForMobility()
            }
        }
    }

    fun selectMobilityCameraSource(source: MobilityCameraSourcePreference) {
        val previous = preferences.preferredSource.value
        preferences.setPreferredSource(source)

        // Serialized source transition order:
        // 1. Advance analysis generation while inactive & cancel obsolete obstacle speech
        // 2. Stop admitting & clear pending frames + stop previous acquisition source
        // 3. Recover any transient detector error before activating new source
        isUvcDisconnectSpeechSentForEpisode = false
        isUvcReconnectAnnouncementPending = false
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        invalidateMobilityPerception(
            reEnable = false,
            reason = if (previous == source) "Source refreshed ($source)" else "Switching camera source to $source"
        )
        onClearFrameAnalyzers()
        onReleasePhoneCameraX(CameraState.Idle)
        objectDetector.recoverFromTransientError()

        if (currentActiveMode != VisionMode.NAVIGATE || !isMobilityAssistanceActive || isMobilityPaused) {
            onUpdateHealthTicker()
            refreshMobilityCameraState()
            refreshPerceptionHealth()
            return
        }

        when (source) {
            MobilityCameraSourcePreference.PHONE_CAMERA -> activatePhoneCameraForMobility()
            MobilityCameraSourcePreference.USB_WEBCAM -> {
                directUvcBridge.startMonitoring()
                activateUsbWebcamForMobility()
            }
        }
    }

    fun selectMobilityUvcDevice(deviceName: String) {
        directUvcBridge.selectUvcDevice(deviceName)
        refreshMobilityCameraState()
    }

    fun selectMobilityUvcResolution(resolution: UvcResolution) {
        preferences.setPreferredUvcResolution(resolution)
        if (preferences.preferredSource.value == MobilityCameraSourcePreference.USB_WEBCAM &&
            isMobilityAssistanceActive && !isMobilityPaused && !isDiagnosticSessionActive
        ) {
            invalidateMobilityPerception(
                reEnable = false,
                reason = "Switching USB webcam resolution to ${resolution.sizeKey}"
            )
            directUvcBridge.selectResolution(resolution)
        } else {
            directUvcBridge.setRequestedResolution(resolution)
        }
        refreshMobilityCameraState()
    }

    fun retryMobilityCamera() {
        if (preferences.preferredSource.value == MobilityCameraSourcePreference.USB_WEBCAM) {
            isMobilityPaused = false
            isUvcDisconnectSpeechSentForEpisode = false
            objectDetector.recoverFromTransientError()
            onStartUsbHostMonitoring()
            directUvcBridge.startMonitoring()
            directUvcBridge.refreshDevices()
            directUvcBridge.setRequestedResolution(preferences.preferredUvcResolution.value)
            directUvcBridge.retryConnection()
            onUpdateHealthTicker()
            refreshMobilityCameraState()
        } else {
            resumeMobilityAssistance()
        }
    }

    fun requestMobilityUsbPermission(): Boolean {
        if (!directUvcBridge.uvcState.value.isSupportedInBuild) return false
        onStartUsbHostMonitoring()
        directUvcBridge.startMonitoring()
        return directUvcBridge.requestUsbPermission()
    }

    private fun activatePhoneCameraForMobility() {
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        isDirectUvcSelectedInDiagnostics = false
        objectDetector.recoverFromTransientError()
        invalidateMobilityPerception(
            reEnable = true,
            reason = "Activating phone camera for NAVIGATE"
        )
        onAttachPhoneYoloAnalyzer()
        onBindPhoneCameraX()
        onUpdateHealthTicker()
        refreshMobilityCameraState()
    }

    private fun activateUsbWebcamForMobility() {
        onClearFrameAnalyzers()
        onReleasePhoneCameraX(CameraState.Idle)
        isDirectUvcSelectedInDiagnostics = false
        objectDetector.recoverFromTransientError()
        invalidateMobilityPerception(
            reEnable = false,
            reason = "Activating USB webcam for NAVIGATE"
        )
        directUvcBridge.startPreview(preferences.preferredUvcResolution.value)
        onUpdateHealthTicker()
        refreshMobilityCameraState()
    }

    fun onModeChanged(newMode: VisionMode, enrollmentActive: Boolean) {
        currentActiveMode = newMode
        isEnrollmentActive = enrollmentActive
        if (enrollmentActive || isDiagnosticSessionActive) {
            return
        }
        if (newMode != VisionMode.NAVIGATE) {
            isMobilityAssistanceActive = false
            isMobilityPaused = false
            isUvcDisconnectSpeechSentForEpisode = false
            isUvcReconnectAnnouncementPending = false
            directUvcBridge.setFrameConsumer(null)
            directUvcBridge.stopPreview()
            directUvcBridge.stopMonitoring()
            onStopUsbHostMonitoring()
            invalidateMobilityPerception(reEnable = false, reason = "Exited NAVIGATE to $newMode")
        } else {
            pipelineActivatedElapsedMs = elapsedTimeProvider()
            val enableNavPhone = !isMobilityPaused &&
                preferences.preferredSource.value == MobilityCameraSourcePreference.PHONE_CAMERA
            invalidateMobilityPerception(reEnable = enableNavPhone, reason = "Switched to NAVIGATE mode")
        }
        onUpdateHealthTicker()
        refreshMobilityCameraState()
        refreshPerceptionHealth()
    }

    fun setDiagnosticFlags(
        isDiagnosticActive: Boolean,
        isDirectUvcSelected: Boolean,
        cameraXDetectionRequested: Boolean,
        uvcDetectionRequested: Boolean
    ) {
        isDiagnosticSessionActive = isDiagnosticActive
        isDirectUvcSelectedInDiagnostics = isDirectUvcSelected
        isDiagnosticCameraXDetectionEnabled = cameraXDetectionRequested
        isDiagnosticUvcDetectionEnabled = uvcDetectionRequested
        onUpdateHealthTicker()
        refreshPerceptionHealth()
    }

    fun invalidateMobilityPerception(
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
        refreshPerceptionHealth()
        return newGen
    }

    fun attachDirectUvcSession(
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
            refreshPerceptionHealth()
        }
        return active && changed
    }

    fun submitDirectUvcFrame(frame: CameraFrame) {
        uvcAnalysisRunner.submit(frame)
    }

    fun onYoloEvaluationUpdated() {
        val yolo = yoloAnalyzer.yoloState.value
        val uvc = directUvcBridge.uvcState.value
        if (isUvcReconnectAnnouncementPending &&
            isMobilityAssistanceActive &&
            !isMobilityPaused &&
            !isDiagnosticSessionActive &&
            currentActiveMode == VisionMode.NAVIGATE &&
            preferences.preferredSource.value == MobilityCameraSourcePreference.USB_WEBCAM &&
            uvc.sessionState.isLiveVideoActive &&
            yolo.lastValidInferenceElapsedMs > 0L &&
            yolo.analysisGeneration == yoloAnalyzer.currentGeneration()
        ) {
            isUvcReconnectAnnouncementPending = false
            isUvcDisconnectSpeechSentForEpisode = false
            speechController?.submit(
                SpeechEvent(
                    message = "USB camera connected. Obstacle detection active.",
                    source = SpeechSource.SYSTEM,
                    priority = SpeechPriority.NORMAL,
                    interruptionPolicy = SpeechInterruptionPolicy.PREEMPT_LOWER,
                    mode = VisionMode.NAVIGATE,
                    deduplicationKey = "usb_webcam_reconnected"
                )
            )
        }
        refreshPerceptionHealth()
        refreshMobilityCameraState()
    }

    fun onUvcStateChanged(uvcSnap: UvcDiagnosticState) {
        val prevSessionState = lastObservedUvcSessionState
        lastObservedUvcSessionState = uvcSnap.sessionState

        val inDiagnosticUvc = isDiagnosticSessionActive && isDirectUvcSelectedInDiagnostics
        val inNormalUvcMobility = isMobilityAssistanceActive &&
            !isDiagnosticSessionActive &&
            !isEnrollmentActive &&
            !isMobilityPaused &&
            currentActiveMode == VisionMode.NAVIGATE &&
            preferences.preferredSource.value == MobilityCameraSourcePreference.USB_WEBCAM

        if (inDiagnosticUvc) {
            if (!uvcSnap.sessionState.isLiveVideoActive || !isDiagnosticUvcDetectionEnabled) {
                directUvcBridge.setFrameConsumer(null)
                attachDirectUvcSession(uvcSnap.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
            } else {
                directUvcBridge.setFrameConsumer { frame -> submitDirectUvcFrame(frame) }
                attachDirectUvcSession(uvcSnap.sessionGeneration, isStreaming = true, isDetectionEnabled = true)
            }
        } else if (inNormalUvcMobility) {
            when (uvcSnap.sessionState) {
                UvcSessionState.STREAMING -> {
                    if (uvcSnap.isStreamStalled) {
                        directUvcBridge.setFrameConsumer(null)
                        attachDirectUvcSession(uvcSnap.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
                    } else if (uvcSnap.sessionGeneration > 0L) {
                        if (prevSessionState != UvcSessionState.STREAMING) {
                            objectDetector.recoverFromTransientError()
                        }
                        directUvcBridge.setFrameConsumer { frame -> submitDirectUvcFrame(frame) }
                        attachDirectUvcSession(uvcSnap.sessionGeneration, isStreaming = true, isDetectionEnabled = true)
                    }
                }
                UvcSessionState.DISCONNECTED,
                UvcSessionState.ERROR -> {
                    directUvcBridge.setFrameConsumer(null)
                    invalidateMobilityPerception(
                        reEnable = false,
                        reason = uvcSnap.lastError ?: "USB webcam disconnected"
                    )
                    if (uvcSnap.sessionState == UvcSessionState.DISCONNECTED || uvcSnap.isStreamStalled) {
                        isUvcReconnectAnnouncementPending = true
                        if (!isUvcDisconnectSpeechSentForEpisode) {
                            isUvcDisconnectSpeechSentForEpisode = true
                            speechController?.submit(
                                SpeechEvent(
                                    message = "USB camera disconnected. Obstacle detection unavailable.",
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
                        attachDirectUvcSession(uvcSnap.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
                    }
                }
            }
        }

        onUpdateHealthTicker()
        refreshMobilityCameraState()
        refreshPerceptionHealth()
    }

    fun refreshMobilityCameraState() {
        val prefSource = preferences.preferredSource.value
        val prefRes = preferences.preferredUvcResolution.value
        val uvc = directUvcBridge.uvcState.value
        val usb = getUsbSnapshot()
        val camState = getCameraXState()

        val isUvcAttached = uvc.activeDevice != null || usb.hasVideoClassDevice || uvc.availableDevices.isNotEmpty()
        val webcamName = uvc.activeDevice?.displayName
            ?: usb.devices.firstOrNull { it.hasVideoClassInterface }?.productName

        val status: MobilityCameraStatus
        val statusMsg: String
        val activeSource: MobilityCameraSourcePreference?
        val lastErr: String?

        if (isMobilityPaused) {
            status = MobilityCameraStatus.PAUSED
            statusMsg = "Assistance paused"
            activeSource = null
            lastErr = null
        } else if (prefSource == MobilityCameraSourcePreference.USB_WEBCAM) {
            when (uvc.sessionState) {
                UvcSessionState.STREAMING -> if (uvc.isStreamStalled) {
                    status = MobilityCameraStatus.UNAVAILABLE
                    statusMsg = "USB webcam stalled"
                    activeSource = null
                    lastErr = uvc.lastError
                } else {
                    status = MobilityCameraStatus.STREAMING
                    statusMsg = "USB webcam connected (${uvc.negotiatedResolutionLabel})"
                    activeSource = MobilityCameraSourcePreference.USB_WEBCAM
                    lastErr = null
                }
                UvcSessionState.WAITING_FOR_FIRST_FRAME -> {
                    status = MobilityCameraStatus.WAITING_FOR_FRAMES
                    statusMsg = "Waiting for USB webcam frames"
                    activeSource = MobilityCameraSourcePreference.USB_WEBCAM
                    lastErr = null
                }
                UvcSessionState.CONNECTING -> {
                    status = MobilityCameraStatus.INITIALIZING
                    statusMsg = "Connecting USB webcam"
                    activeSource = null
                    lastErr = null
                }
                UvcSessionState.WAITING_USB_PERMISSION -> {
                    status = MobilityCameraStatus.WAITING_USB_PERMISSION
                    statusMsg = "Waiting for USB permission"
                    activeSource = null
                    lastErr = null
                }
                UvcSessionState.PERMISSION_REQUIRED -> {
                    status = MobilityCameraStatus.PERMISSION_REQUIRED
                    statusMsg = "USB permission required"
                    activeSource = null
                    lastErr = uvc.lastError
                }
                UvcSessionState.DISCONNECTED -> {
                    status = MobilityCameraStatus.UNAVAILABLE
                    statusMsg = "USB webcam disconnected"
                    activeSource = null
                    lastErr = uvc.lastError
                }
                UvcSessionState.ERROR -> {
                    status = MobilityCameraStatus.ERROR
                    statusMsg = uvc.statusMessage
                    activeSource = null
                    lastErr = uvc.lastError
                }
                UvcSessionState.DEVICE_DETECTED -> {
                    status = MobilityCameraStatus.INITIALIZING
                    statusMsg = "USB webcam detected"
                    activeSource = null
                    lastErr = null
                }
                UvcSessionState.IDLE -> {
                    status = if (isUvcAttached) MobilityCameraStatus.INITIALIZING else MobilityCameraStatus.UNAVAILABLE
                    statusMsg = if (isUvcAttached) "USB webcam ready" else "No USB webcam detected"
                    activeSource = null
                    lastErr = if (isUvcAttached) null else "Connect a USB webcam or switch to phone camera."
                }
                UvcSessionState.UNSUPPORTED_IN_BUILD -> {
                    status = MobilityCameraStatus.UNAVAILABLE
                    statusMsg = uvc.statusMessage
                    activeSource = null
                    lastErr = uvc.statusMessage
                }
            }
        } else {
            when (camState) {
                is CameraState.Streaming -> {
                    status = MobilityCameraStatus.STREAMING
                    statusMsg = "Phone camera active"
                    activeSource = MobilityCameraSourcePreference.PHONE_CAMERA
                    lastErr = null
                }
                CameraState.Initializing -> {
                    status = MobilityCameraStatus.INITIALIZING
                    statusMsg = "Starting phone camera"
                    activeSource = null
                    lastErr = null
                }
                is CameraState.PermissionRequired -> {
                    status = MobilityCameraStatus.PERMISSION_REQUIRED
                    statusMsg = "Camera permission needed"
                    activeSource = null
                    lastErr = "Allow camera permission to use phone camera."
                }
                CameraState.Paused -> {
                    status = MobilityCameraStatus.PAUSED
                    statusMsg = "Assistance paused"
                    activeSource = null
                    lastErr = null
                }
                is CameraState.Error -> {
                    status = MobilityCameraStatus.ERROR
                    statusMsg = camState.message
                    activeSource = null
                    lastErr = camState.message
                }
                CameraState.Idle -> {
                    status = MobilityCameraStatus.IDLE
                    statusMsg = "Ready"
                    activeSource = null
                    lastErr = null
                }
            }
        }

        _mobilityCameraState.value = MobilityCameraUiState(
            preferredSource = prefSource,
            activeSource = activeSource,
            status = status,
            statusMessage = statusMsg,
            isPaused = isMobilityPaused,
            isUsbWebcamAttached = isUvcAttached,
            attachedWebcamName = webcamName,
            availableWebcams = uvc.availableDevices,
            hasCameraPermission = usb.hasCameraPermission,
            hasUsbPermission = uvc.hasUsbPermission,
            requestedResolution = if (uvc.activeDevice != null) uvc.requestedResolution else prefRes,
            negotiatedResolution = uvc.negotiatedResolution,
            supportedResolutions = uvc.supportedResolutions,
            isStreamStalled = uvc.isStreamStalled,
            lastError = lastErr
        )
    }

    fun refreshPerceptionHealth() {
        val yolo = yoloAnalyzer.yoloState.value
        val uvc = directUvcBridge.uvcState.value
        val isNormalUvcPath = !isDiagnosticSessionActive &&
            currentActiveMode == VisionMode.NAVIGATE &&
            preferences.preferredSource.value == MobilityCameraSourcePreference.USB_WEBCAM
        val isUvcPath = isDirectUvcSelectedInDiagnostics || isNormalUvcPath || lastAttachedUvcSessionId > 0L

        val input = if (isUvcPath) {
            val isEnabled = when {
                isDiagnosticSessionActive -> isDiagnosticUvcDetectionEnabled && lastAttachedUvcDetectionEnabled
                isMobilityPaused || !isMobilityAssistanceActive -> false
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
                ?: if (uvc.isStreamStalled) "Direct UVC frame stream stalled" else uvc.statusMessage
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
                isEnrollmentActive || isMobilityPaused -> false
                else -> currentActiveMode == VisionMode.NAVIGATE && isMobilityAssistanceActive
            }
            val unavailableReason = when (camState) {
                is CameraState.Error -> camState.message
                is CameraState.PermissionRequired -> "Camera permission required"
                is CameraState.Paused -> "Camera paused"
                is CameraState.Idle -> "Camera stopped"
                CameraState.Initializing -> "Camera initializing"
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
        _perceptionHealth.value = PerceptionHealthEvaluator.evaluate(input, healthConfig)
    }

    fun release() {
        uvcAnalysisRunner.shutdown()
    }
}
