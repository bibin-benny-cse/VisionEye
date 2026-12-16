package com.bibin.visioneye.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.ai.PreviewCoordinateMapper
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.currency.CurrencyDenomination
import com.bibin.visioneye.currency.CurrencyState
import com.bibin.visioneye.data.model.UserPreferences
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.path.PathAssistanceState
import com.bibin.visioneye.path.PathSegmentationMask
import com.bibin.visioneye.people.PeopleState
import com.bibin.visioneye.read.ReadState
import kotlin.math.roundToInt
import com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState
import com.bibin.visioneye.ui.accessibility.AssistiveHapticTracker
import com.bibin.visioneye.ui.accessibility.HapticEventType
import com.bibin.visioneye.ui.accessibility.NativeHapticFeedbackHelper
import com.bibin.visioneye.ui.components.VisionAssistanceScaffold
import com.bibin.visioneye.ui.components.VisionHomeAndVoiceBar
import com.bibin.visioneye.ui.components.VisionIconType
import com.bibin.visioneye.ui.components.VisionPrimaryButton
import com.bibin.visioneye.ui.components.VisionScreenHeader
import com.bibin.visioneye.ui.components.VisionSecondaryButton
import com.bibin.visioneye.ui.components.VisionStatusIndicator
import com.bibin.visioneye.ui.components.VisionStatusSeverity
import com.bibin.visioneye.ui.theme.PaletteAmberPrimary
import com.bibin.visioneye.ui.theme.PaletteObsidianBackground
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import com.bibin.visioneye.voice.ScreenVoiceActions
import com.bibin.visioneye.voice.VoiceController
import com.bibin.visioneye.voice.VoiceInputState
import com.bibin.visioneye.voice.VoiceScreenContext

/**
 * Shared Live Camera Assistance Screen serving:
 * - [VisionMode.NAVIGATE] (Obstacle Detection)
 * - [VisionMode.READ] (Read Text / OCR)
 * - [VisionMode.CURRENCY] (Identify Money)
 * - [VisionMode.PEOPLE] (Recognize People)
 *
 * Preserves rear CameraX preview, optional bounding-box overlay, centralized speech coordination,
 * voice action registration, and accessible TalkBack hierarchy.
 */
@Composable
fun CameraAssistanceScreen(
    currentMode: VisionMode,
    cameraController: CameraController,
    onStopCamera: () -> Unit,
    onOpenSavedPeople: () -> Unit = {},
    voiceController: VoiceController? = null,
    onSwitchMode: (VisionMode) -> Unit = {},
    hapticFeedbackEnabled: Boolean = UserPreferences().hapticFeedbackEnabled,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val lifecycleOwner = LocalLifecycleOwner.current
    val hostView = LocalView.current
    val cameraState by cameraController.state.collectAsState()
    val diagnostics by cameraController.diagnostics.collectAsState()
    val yoloState by cameraController.yoloState.collectAsState()
    val pathState by cameraController.pathState.collectAsState()
    val readState by cameraController.readState.collectAsState()
    val peopleState by cameraController.peopleState.collectAsState()
    val currencyState by cameraController.currencyState.collectAsState()
    val voiceState = if (voiceController != null) voiceController.state.collectAsState().value else null
    val voiceDiagnostics = if (voiceController != null) voiceController.diagnostics.collectAsState().value else null

    var showDebugOverlay by remember { mutableStateOf(true) }
    var isForegroundStarted by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    var hasCameraPermission by remember {
        mutableStateOf(cameraController.checkCameraPermission())
    }
    val hapticTracker = remember { AssistiveHapticTracker() }
    val systemHapticAvailable = remember(hostView) {
        NativeHapticFeedbackHelper.isSystemHapticEnabled(hostView)
    }
    var lastHapticEvent by remember { mutableStateOf<HapticEventType?>(null) }

    val screenTitle = when (currentMode) {
        VisionMode.NAVIGATE -> "Obstacle Detection"
        VisionMode.PATH_ASSISTANCE -> "Walkable Path"
        VisionMode.READ -> "Read Text"
        VisionMode.CURRENCY -> "Identify Money"
        VisionMode.PEOPLE -> "Recognize People"
        else -> currentMode.displayName
    }

    fun triggerRestrainedHaptic(type: HapticEventType, failureSignature: String? = null) {
        val shouldFire = when (type) {
            HapticEventType.VOICE_ACTIVATION ->
                hapticTracker.shouldTriggerVoiceActivation(hapticFeedbackEnabled, systemHapticAvailable)
            HapticEventType.COMMAND_ACCEPTED ->
                hapticTracker.shouldTriggerCommandAccepted(hapticFeedbackEnabled, systemHapticAvailable)
            HapticEventType.ASSISTANCE_FAILURE ->
                hapticTracker.shouldTriggerFailure(
                    failureSignature = failureSignature ?: "FAILURE",
                    hapticPreferenceEnabled = hapticFeedbackEnabled,
                    systemHapticAvailable = systemHapticAvailable
                )
            HapticEventType.ASSISTANCE_STOPPED ->
                hapticTracker.shouldTriggerAssistanceStopped(hapticFeedbackEnabled, systemHapticAvailable)
        }
        if (shouldFire) {
            NativeHapticFeedbackHelper.perform(hostView, type)
            lastHapticEvent = hapticTracker.latestHapticEvent
        }
    }

    fun exitToHome() {
        triggerRestrainedHaptic(HapticEventType.ASSISTANCE_STOPPED)
        cameraController.stopCamera()
        onStopCamera()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> isForegroundStarted = true
                Lifecycle.Event.ON_RESUME -> {
                    isForegroundStarted = true
                    val grantedNow = cameraController.checkCameraPermission()
                    if (grantedNow != hasCameraPermission) {
                        hasCameraPermission = grantedNow
                        if (!grantedNow) {
                            cameraController.unbindCamera()
                        }
                    }
                }
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> isForegroundStarted = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.unbindCamera()
        }
    }

    val isTerminalModelError = when (currentMode) {
        VisionMode.NAVIGATE -> isTerminalModelFailure(yoloState.statusCode)
        VisionMode.PATH_ASSISTANCE -> isTerminalModelFailure(pathState.statusCode)
        else -> false
    }
    val shouldKeepScreenOn = currentMode.requiresCamera &&
        hasCameraPermission &&
        isForegroundStarted &&
        cameraState !is CameraState.Error &&
        cameraState !is CameraState.Paused &&
        cameraState !is CameraState.PermissionRequired &&
        !isTerminalModelError

    DisposableEffect(shouldKeepScreenOn, hostView) {
        val activity = findHostActivity(hostView.context)
        hostView.keepScreenOn = shouldKeepScreenOn
        if (shouldKeepScreenOn) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            hostView.keepScreenOn = false
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Restrained transition haptic feedback for voice recognition and failure transitions
    var wasVoiceListening by remember { mutableStateOf(false) }
    LaunchedEffect(voiceState, voiceDiagnostics?.lastCommandOutcome) {
        val nowListening = voiceState is VoiceInputState.Listening || voiceState is VoiceInputState.Dictating
        if (nowListening && !wasVoiceListening) {
            triggerRestrainedHaptic(HapticEventType.VOICE_ACTIVATION)
        }
        wasVoiceListening = nowListening

        if (voiceState is VoiceInputState.SpeakingResult && voiceDiagnostics?.lastCommandOutcome == "Success") {
            triggerRestrainedHaptic(HapticEventType.COMMAND_ACCEPTED)
        }
    }

    LaunchedEffect(
        cameraState,
        yoloState.statusCode,
        yoloState.isReady,
        yoloState.isInitializing,
        pathState.statusCode,
        pathState.isReady,
        pathState.isInitializing
    ) {
        val currentCameraState = cameraState
        val failureKey = when {
            currentCameraState is CameraState.Error -> "CAMERA:${currentCameraState.message}"
            currentMode == VisionMode.NAVIGATE && !yoloState.isReady && !yoloState.isInitializing &&
                (isTerminalModelError || yoloState.statusCode == DetectorStatusCode.INFERENCE_ERROR) ->
                "YOLO:${yoloState.statusCode}"
            currentMode == VisionMode.PATH_ASSISTANCE && !pathState.isReady && !pathState.isInitializing &&
                (isTerminalModelError || pathState.statusCode == DetectorStatusCode.INFERENCE_ERROR) ->
                "PATH:${pathState.statusCode}"
            else -> null
        }
        val modeReady = when (currentMode) {
            VisionMode.NAVIGATE -> yoloState.isReady
            VisionMode.PATH_ASSISTANCE -> pathState.isReady
            else -> true
        }
        if (failureKey != null) {
            triggerRestrainedHaptic(HapticEventType.ASSISTANCE_FAILURE, failureSignature = failureKey)
        } else if (currentCameraState is CameraState.Streaming && modeReady) {
            hapticTracker.clearFailureSignature()
        }

        val errorLabel = when {
            currentCameraState is CameraState.Error -> currentCameraState.message
            currentCameraState is CameraState.PermissionRequired -> "Camera permission required"
            currentMode == VisionMode.NAVIGATE && !yoloState.isReady && !yoloState.isInitializing ->
                yoloState.initializationError ?: yoloState.currentInferenceError ?: yoloState.statusMessage
            currentMode == VisionMode.PATH_ASSISTANCE && !pathState.isReady && !pathState.isInitializing ->
                pathState.diagnosticDetails ?: pathState.statusMessage
            else -> null
        }
        cameraController.updateAccessibilityDiagnostics(
            AccessibilityDiagnosticsState(
                keepScreenOnActive = shouldKeepScreenOn,
                hapticPreferenceEnabled = hapticFeedbackEnabled,
                systemHapticAvailable = systemHapticAvailable,
                latestHapticEvent = lastHapticEvent,
                accessibilityErrorState = errorLabel
            )
        )
    }

    LaunchedEffect(shouldKeepScreenOn, lastHapticEvent) {
        cameraController.updateAccessibilityDiagnostics(
            AccessibilityDiagnosticsState(
                keepScreenOnActive = shouldKeepScreenOn,
                hapticPreferenceEnabled = hapticFeedbackEnabled,
                systemHapticAvailable = systemHapticAvailable,
                latestHapticEvent = lastHapticEvent,
                accessibilityErrorState = cameraController.accessibilityDiagnostics.value.accessibilityErrorState
            )
        )
    }

    DisposableEffect(currentMode, showDebugOverlay, voiceController) {
        val screenContext = when (currentMode) {
            VisionMode.NAVIGATE -> VoiceScreenContext.CAMERA_NAVIGATE
            VisionMode.PATH_ASSISTANCE -> VoiceScreenContext.CAMERA_PATH_ASSISTANCE
            VisionMode.READ -> VoiceScreenContext.CAMERA_READ
            VisionMode.CURRENCY -> VoiceScreenContext.CAMERA_CURRENCY
            VisionMode.PEOPLE -> VoiceScreenContext.CAMERA_PEOPLE
            else -> VoiceScreenContext.CAMERA_NAVIGATE
        }
        if (voiceController != null) {
            voiceController.setScreenContext(screenContext)
            val actions = ScreenVoiceActions.createCameraAssistanceActions(
                currentMode = currentMode,
                cameraController = cameraController,
                onStopCamera = ::exitToHome,
                getShowDebugOverlay = { showDebugOverlay },
                onToggleOverlay = { showDebugOverlay = !showDebugOverlay },
                onSwitchMode = onSwitchMode,
                onStopSpeaking = { voiceController.stopSpeakingOutput() }
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(screenContext)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted) {
            cameraController.startCamera()
        }
    }

    BackHandler {
        exitToHome()
    }

    if (!hasCameraPermission) {
        CameraPermissionScreen(
            title = screenTitle,
            onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            onBack = ::exitToHome,
            voiceController = voiceController,
            modifier = modifier
        )
        return
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 1. Live CameraX preview (hidden from TalkBack so preview surface does not steal focus)
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        implementationMode = PreviewView.ImplementationMode.PERFORMANCE
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        cameraController.bindCamera(lifecycleOwner, this.surfaceProvider)
                    }
                },
                update = { previewView ->
                    if (cameraState is CameraState.Idle) {
                        cameraController.bindCamera(lifecycleOwner, previewView.surfaceProvider)
                    }
                }
            )

            // 2. Preserved detection overlays for low-vision & visual debugging
            if (showDebugOverlay) {
                val currentPathMask = pathState.mask
                if (currentMode == VisionMode.NAVIGATE &&
                    cameraState is CameraState.Streaming &&
                    yoloState.isReady &&
                    !yoloState.isFrameStale &&
                    yoloState.detections.isNotEmpty()
                ) {
                    DetectionOverlay(
                        detections = yoloState.detections,
                        streamWidth = diagnostics.imageWidth,
                        streamHeight = diagnostics.imageHeight,
                        selectedAlerts = yoloState.relevantObstacles.ifEmpty { yoloState.selectedAlerts },
                        leftZoneBoundary = yoloState.spatialConfig.leftZoneBoundary,
                        rightZoneBoundary = yoloState.spatialConfig.rightZoneBoundary,
                        showZoneGuides = true
                    )
                } else if (currentMode == VisionMode.PATH_ASSISTANCE &&
                    cameraState is CameraState.Streaming &&
                    pathState.isReady &&
                    currentPathMask != null
                ) {
                    PathMaskOverlay(
                        mask = currentPathMask,
                        streamWidth = diagnostics.imageWidth,
                        streamHeight = diagnostics.imageHeight
                    )
                } else if (currentMode == VisionMode.CURRENCY && currencyState.isReady && currencyState.detections.isNotEmpty()) {
                    DetectionOverlay(
                        detections = currencyState.detections.map { it.toGenericDetection() },
                        streamWidth = diagnostics.imageWidth,
                        streamHeight = diagnostics.imageHeight
                    )
                } else if (currentMode == VisionMode.PEOPLE && peopleState.detections.isNotEmpty()) {
                    DetectionOverlay(
                        detections = peopleState.detections,
                        streamWidth = diagnostics.imageWidth,
                        streamHeight = diagnostics.imageHeight
                    )
                }
            }

            // 3. Structured accessible HUD layout
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(
                        horizontal = VisionEyeTokens.ScreenHorizontalPadding,
                        vertical = VisionEyeTokens.ScreenVerticalPadding
                    ),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Header with Back button and live status chip
                Surface(
                    shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                    color = colors.background.copy(alpha = 0.88f)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        VisionScreenHeader(
                            title = screenTitle,
                            onBack = ::exitToHome,
                            backLabel = "Back to Home",
                            trailingAction = {
                                val (statusText, severity) = when {
                                    cameraState is CameraState.Error -> "Unavailable" to VisionStatusSeverity.ERROR
                                    cameraState is CameraState.Paused -> "Stopped" to VisionStatusSeverity.NEUTRAL
                                    cameraState is CameraState.Initializing -> "Starting" to VisionStatusSeverity.WARNING
                                    currentMode == VisionMode.NAVIGATE && yoloState.isInitializing ->
                                        "Model loading" to VisionStatusSeverity.WARNING
                                    currentMode == VisionMode.PATH_ASSISTANCE && pathState.isInitializing ->
                                        "Model loading" to VisionStatusSeverity.WARNING
                                    currentMode == VisionMode.PATH_ASSISTANCE && !pathState.isReady ->
                                        "Unavailable" to VisionStatusSeverity.ERROR
                                    currentMode == VisionMode.CURRENCY &&
                                        currencyState.statusCode == DetectorStatusCode.INITIALIZING ->
                                        "Model loading" to VisionStatusSeverity.WARNING
                                    currentMode == VisionMode.CURRENCY && !currencyState.isReady ->
                                        "Unavailable" to VisionStatusSeverity.ERROR
                                    currentMode == VisionMode.NAVIGATE &&
                                        yoloState.visibilityDiagnostics.warningActive ->
                                        "Low light" to VisionStatusSeverity.WARNING
                                    cameraState is CameraState.Streaming -> "Live" to VisionStatusSeverity.SUCCESS
                                    else -> "Ready" to VisionStatusSeverity.NEUTRAL
                                }
                                VisionStatusIndicator(
                                    text = statusText,
                                    severity = severity,
                                    announceChanges = false
                                )
                            }
                        )
                    }
                }

                // Bottom structured status, result, primary/secondary actions, and Voice + Home bar
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ModeResultAndActionPanel(
                        currentMode = currentMode,
                        cameraState = cameraState,
                        yoloState = yoloState,
                        pathState = pathState,
                        readState = readState,
                        currencyState = currencyState,
                        peopleState = peopleState,
                        showDebugOverlay = showDebugOverlay,
                        onToggleOverlay = { showDebugOverlay = !showDebugOverlay },
                        onRetryCamera = { cameraController.startCamera() },
                        onRetryDetection = { cameraController.retryObjectDetection() },
                        onRetryPath = { cameraController.retryPathDetection() },
                        onCapturePageNow = { cameraController.capturePageNow() },
                        onScanAgain = { cameraController.scanAgain() },
                        onRepeatRead = { cameraController.repeatReadText() },
                        onStopReading = {
                            cameraController.stopReading()
                            voiceController?.stopSpeakingOutput()
                        },
                        onOpenSavedPeople = onOpenSavedPeople,
                        onCheckNavigateStatus = {
                            if (voiceController?.executeActionById("camera_navigate_status") != true) {
                                cameraController.startCamera()
                            }
                        },
                        onRepeatAlert = {
                            voiceController?.executeActionById("camera_navigate_repeat")
                        },
                        onCheckPathStatus = {
                            voiceController?.executeActionById("camera_path_status")
                        },
                        onRepeatPath = {
                            voiceController?.executeActionById("camera_path_repeat")
                        },
                        onStopSpeech = {
                            if (voiceController?.executeActionById("camera_stop_speaking") != true) {
                                voiceController?.stopSpeakingOutput()
                            }
                        },
                        hasSpeechControl = voiceController != null
                    )

                    Surface(
                        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                        color = colors.background.copy(alpha = 0.92f)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                        ) {
                            VisionHomeAndVoiceBar(
                                onHomeClick = ::exitToHome,
                                voiceController = voiceController
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeResultAndActionPanel(
    currentMode: VisionMode,
    cameraState: CameraState,
    yoloState: YoloDebugState,
    pathState: PathAssistanceState = PathAssistanceState(),
    readState: ReadState,
    currencyState: CurrencyState,
    peopleState: PeopleState,
    showDebugOverlay: Boolean,
    onToggleOverlay: () -> Unit,
    onRetryCamera: () -> Unit,
    onRetryDetection: () -> Unit,
    onRetryPath: () -> Unit = {},
    onCapturePageNow: () -> Unit,
    onScanAgain: () -> Unit,
    onRepeatRead: () -> Unit = {},
    onStopReading: () -> Unit = {},
    onOpenSavedPeople: () -> Unit,
    onCheckNavigateStatus: () -> Unit = {},
    onRepeatAlert: () -> Unit = {},
    onCheckPathStatus: () -> Unit = {},
    onRepeatPath: () -> Unit = {},
    onStopSpeech: () -> Unit = {},
    hasSpeechControl: Boolean = false
) {
    val colors = VisionEyeTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.background.copy(alpha = 0.92f),
        border = BorderStroke(VisionEyeTokens.BorderWidthStandard, colors.border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (cameraState is CameraState.Error) {
                Text(
                    text = "Camera unavailable",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.emergencyAccent,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = cameraState.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primaryText
                )
                VisionPrimaryButton(
                    text = "Retry camera",
                    iconType = VisionIconType.RETRY,
                    onClick = onRetryCamera,
                    accessibilityLabel = "Retry camera initialization"
                )
                return@Column
            }

            when (currentMode) {
                VisionMode.NAVIGATE -> {
                    val isModelTerminal = isTerminalModelFailure(yoloState.statusCode)
                    val isPausedOrStopped = cameraState is CameraState.Idle || cameraState is CameraState.Paused
                    val isLimitedVisibility = yoloState.visibilityDiagnostics.warningActive

                    val primaryAlert = when {
                        isPausedOrStopped -> "Visual assistance stopped"
                        cameraState is CameraState.Initializing -> "Starting visual assistance"
                        yoloState.isInitializing -> "Camera ready — model initializing"
                        yoloState.statusCode == DetectorStatusCode.INFERENCE_ERROR || yoloState.isFrameStale ->
                            "Inference interrupted"
                        isModelTerminal || !yoloState.isReady -> "Model unavailable"
                        else -> yoloState.relevantObstacles.firstOrNull()?.spokenMessage
                            ?: yoloState.selectedAlerts.firstOrNull()?.spokenMessage
                            ?: "No objects detected at the moment"
                    }
                    val detailText = when {
                        isPausedOrStopped ->
                            "Camera is currently paused or stopped. Use Retry camera or Return home."
                        cameraState is CameraState.Initializing ->
                            "Initializing rear camera."
                        yoloState.isInitializing ->
                            "Loading object detection model. Live preview is active."
                        yoloState.statusCode == DetectorStatusCode.INFERENCE_ERROR ->
                            yoloState.currentInferenceError ?: yoloState.diagnosticDetails ?: "Object detection encountered an error."
                        yoloState.isFrameStale ->
                            "Waiting for live camera frames."
                        isModelTerminal || !yoloState.isReady ->
                            yoloState.initializationError ?: yoloState.diagnosticDetails ?: "Object detection model is unavailable."
                        yoloState.relevantObstacles.isNotEmpty() ->
                            "${yoloState.relevantObstacles.size} relevant obstacle(s) in view. Continue using your white cane."
                        else ->
                            "Active visual assistance. Point rear camera forward and continue using your white cane."
                    }

                    Text(
                        text = primaryAlert,
                        style = MaterialTheme.typography.titleLarge,
                        color = if (!isPausedOrStopped && !yoloState.isReady && !yoloState.isInitializing && cameraState !is CameraState.Initializing) {
                            colors.emergencyAccent
                        } else {
                            colors.primaryText
                        },
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )

                    if (isLimitedVisibility && cameraState is CameraState.Streaming && yoloState.isReady && !yoloState.isFrameStale) {
                        VisionStatusIndicator(
                            text = "Visibility may be limited. Try better lighting.",
                            severity = VisionStatusSeverity.WARNING,
                            announceChanges = false
                        )
                    }

                    if (isPausedOrStopped) {
                        VisionPrimaryButton(
                            text = "Start visual assistance",
                            iconType = VisionIconType.RETRY,
                            onClick = onRetryCamera,
                            accessibilityLabel = "Start visual assistance camera"
                        )
                    } else if (!yoloState.isReady && !yoloState.isInitializing && cameraState !is CameraState.Initializing) {
                        VisionPrimaryButton(
                            text = "Retry detection",
                            iconType = VisionIconType.RETRY,
                            enabled = !yoloState.isInitializing,
                            stateLabel = if (yoloState.isInitializing) "Retrying" else "Available",
                            onClick = onRetryDetection,
                            accessibilityLabel = "Retry object detection initialization"
                        )
                    }

                    if (hasSpeechControl) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            VisionSecondaryButton(
                                text = "Status",
                                onClick = onCheckNavigateStatus,
                                modifier = Modifier.weight(1f),
                                stateLabel = if (yoloState.isReady) "Ready" else "Starting",
                                accessibilityLabel = "Check current visual assistance status"
                            )
                            VisionSecondaryButton(
                                text = "Repeat",
                                onClick = onRepeatAlert,
                                modifier = Modifier.weight(1f),
                                accessibilityLabel = "Repeat current valid obstacle announcement"
                            )
                        }
                        VisionSecondaryButton(
                            text = "Stop speech",
                            onClick = onStopSpeech,
                            accessibilityLabel = "Stop current non-emergency obstacle speech"
                        )
                    }

                    if (yoloState.isReady) {
                        VisionSecondaryButton(
                            text = if (showDebugOverlay) "Hide visual boxes" else "Show visual boxes",
                            onClick = onToggleOverlay,
                            stateLabel = if (showDebugOverlay) "Shown" else "Hidden",
                            accessibilityLabel = "Visual detection overlay boxes. Currently ${if (showDebugOverlay) "shown" else "hidden"}."
                        )
                    }
                }

                VisionMode.PATH_ASSISTANCE -> {
                    val isPausedOrStopped = cameraState is CameraState.Idle || cameraState is CameraState.Paused
                    val isModelTerminal = isTerminalModelFailure(pathState.statusCode)
                    val headline = when {
                        isPausedOrStopped -> "Walkable path stopped"
                        cameraState is CameraState.Initializing -> "Starting walkable path assistance"
                        pathState.isInitializing -> "Camera ready — loading path model"
                        pathState.statusCode == DetectorStatusCode.INFERENCE_ERROR || pathState.isFrameStale ->
                            "Walkable path interrupted"
                        isModelTerminal || !pathState.isReady -> pathState.surfaceDescription
                        else -> pathState.surfaceDescription
                    }
                    val detailText = when {
                        isPausedOrStopped ->
                            "Camera is paused or stopped. Start camera or return home."
                        cameraState is CameraState.Initializing ->
                            "Initializing rear camera."
                        pathState.isInitializing ->
                            "Loading indoor/outdoor path segmentation model."
                        isModelTerminal || !pathState.isReady ->
                            pathState.diagnosticDetails
                                ?: "Place deeplabv3_ade20k.tflite in assets/models/ (see PATH_MODEL_SETUP.md)."
                        else ->
                            "Segmentation guide only (green = floor / sidewalk, purple = road). Floor ${(pathState.centerFloorRatio * 100).toInt()}%, sidewalk ${(pathState.centerSidewalkRatio * 100).toInt()}% ahead. Continue using your white cane."
                    }

                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleLarge,
                        color = if (!isPausedOrStopped && !pathState.isReady && !pathState.isInitializing && cameraState !is CameraState.Initializing) {
                            colors.emergencyAccent
                        } else {
                            colors.primaryText
                        },
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )

                    if (isPausedOrStopped) {
                        VisionPrimaryButton(
                            text = "Start visual assistance",
                            iconType = VisionIconType.RETRY,
                            onClick = onRetryCamera,
                            accessibilityLabel = "Start walkable path assistance"
                        )
                    } else if (!pathState.isReady && !pathState.isInitializing && cameraState !is CameraState.Initializing) {
                        VisionPrimaryButton(
                            text = "Retry path model",
                            iconType = VisionIconType.RETRY,
                            onClick = onRetryPath,
                            accessibilityLabel = "Retry walkable path model initialization"
                        )
                    }

                    if (hasSpeechControl) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            VisionSecondaryButton(
                                text = "Status",
                                onClick = onCheckPathStatus,
                                modifier = Modifier.weight(1f),
                                stateLabel = if (pathState.isReady) "Ready" else "Starting",
                                accessibilityLabel = "Check current walkable path status"
                            )
                            VisionSecondaryButton(
                                text = "Repeat",
                                onClick = onRepeatPath,
                                modifier = Modifier.weight(1f),
                                accessibilityLabel = "Repeat current walkable path announcement"
                            )
                        }
                        VisionSecondaryButton(
                            text = "Stop speech",
                            onClick = onStopSpeech,
                            accessibilityLabel = "Stop current speech output"
                        )
                    }

                    if (pathState.isReady) {
                        VisionSecondaryButton(
                            text = if (showDebugOverlay) "Hide mask" else "Show mask",
                            onClick = onToggleOverlay,
                            stateLabel = if (showDebugOverlay) "Shown" else "Hidden",
                            accessibilityLabel = "Segmentation mask overlay. Currently ${if (showDebugOverlay) "shown" else "hidden"}."
                        )
                    }
                }

                VisionMode.READ -> {
                    val statusHeading = when (readState) {
                        is ReadState.Searching -> "Searching for printed text"
                        is ReadState.PageDetected -> "Page detected — hold steady"
                        is ReadState.PageBoundaryNotDetected -> "No clear page border — tap Capture page"
                        is ReadState.Capturing -> if (readState.isVerifiedPage) "Capturing page" else "Capturing full view"
                        is ReadState.ProcessingOcr -> "Reading text"
                        is ReadState.Reading -> "Reading aloud (${readState.chunkIndex + 1} of ${readState.totalChunks})"
                        is ReadState.Completed -> "Reading complete"
                        is ReadState.Error -> "Could not read text"
                    }
                    Text(
                        text = statusHeading,
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText,
                        modifier = Modifier.semantics { heading() }
                    )
                    when (readState) {
                        is ReadState.Reading -> {
                            Text(
                                text = readState.currentChunk,
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.supportingText
                            )
                        }
                        is ReadState.Completed -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 150.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                Text(
                                    text = readState.fullText,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.supportingText
                                )
                            }
                        }
                        else -> {
                            val detailText = when (readState) {
                                is ReadState.Searching -> "Align a page, sign, or label in front of the camera."
                                is ReadState.PageDetected -> "Hold steady for auto capture, or select Capture page."
                                is ReadState.PageBoundaryNotDetected -> "Point at a sign, label, or page and select Capture page."
                                is ReadState.Capturing -> "Taking high-resolution photo."
                                is ReadState.ProcessingOcr -> "Extracting text from image."
                                is ReadState.Error -> readState.message
                                else -> ""
                            }
                            Text(
                                text = detailText,
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.supportingText
                            )
                        }
                    }

                    if (readState is ReadState.Searching ||
                        readState is ReadState.PageDetected ||
                        readState is ReadState.PageBoundaryNotDetected ||
                        readState is ReadState.Error
                    ) {
                        VisionPrimaryButton(
                            text = "Capture page",
                            iconType = VisionIconType.READ_TEXT,
                            onClick = onCapturePageNow,
                            accessibilityLabel = "Capture text in front of camera"
                        )
                    }
                    if (readState is ReadState.Reading) {
                        VisionSecondaryButton(
                            text = "Stop reading",
                            onClick = onStopReading,
                            accessibilityLabel = "Stop reading captured text"
                        )
                    }
                    if (readState is ReadState.Completed) {
                        VisionPrimaryButton(
                            text = "Repeat text",
                            iconType = VisionIconType.READ_TEXT,
                            onClick = onRepeatRead,
                            accessibilityLabel = "Repeat captured document text aloud"
                        )
                        VisionSecondaryButton(
                            text = "Scan another document",
                            iconType = VisionIconType.RETRY,
                            onClick = onScanAgain,
                            accessibilityLabel = "Scan another document or sign"
                        )
                    } else if (readState is ReadState.PageBoundaryNotDetected || readState is ReadState.Error) {
                        VisionSecondaryButton(
                            text = "Scan another document",
                            iconType = VisionIconType.RETRY,
                            onClick = onScanAgain,
                            accessibilityLabel = "Scan another document or sign"
                        )
                    }
                }

                VisionMode.CURRENCY -> {
                    val resultText = if (currencyState.isConfirmed && currencyState.confirmedDenominations.isNotEmpty()) {
                        CurrencyDenomination.formatSpokenAnnouncement(currencyState.confirmedDenominations)
                    } else if (currencyState.isReady && currencyState.detections.isNotEmpty()) {
                        "Banknote detected — hold steady"
                    } else if (currencyState.isReady) {
                        "Hold banknote flat in view"
                    } else if (currencyState.statusCode == DetectorStatusCode.INITIALIZING) {
                        "Loading currency model"
                    } else {
                        "Currency recognition unavailable"
                    }
                    Text(
                        text = resultText,
                        style = MaterialTheme.typography.titleLarge,
                        color = when {
                            currencyState.isConfirmed -> colors.successAccent
                            !currencyState.isReady && currencyState.statusCode != DetectorStatusCode.INITIALIZING -> colors.emergencyAccent
                            else -> colors.primaryText
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    Text(
                        text = if (!currencyState.isReady && currencyState.statusCode != DetectorStatusCode.INITIALIZING) {
                            currencyState.diagnosticDetails ?: currencyState.statusMessage
                        } else {
                            "Supports Indian Rupee banknotes (10 to 500)."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )
                }

                VisionMode.PEOPLE -> {
                    val resultText = when {
                        peopleState.isConfirmed && peopleState.recognizedNames.isNotEmpty() ->
                            PeopleState.formatNames(peopleState.recognizedNames)
                        peopleState.isConfirmed && peopleState.hasUnknownPerson ->
                            "Unknown person detected"
                        else -> "Scanning for saved people"
                    }
                    Text(
                        text = resultText,
                        style = MaterialTheme.typography.titleLarge,
                        color = if (peopleState.isConfirmed && peopleState.recognizedNames.isNotEmpty()) {
                            colors.successAccent
                        } else {
                            colors.primaryText
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    Text(
                        text = "Matches locally saved face profiles.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )
                    VisionSecondaryButton(
                        text = "Saved People",
                        iconType = VisionIconType.MANAGE_PEOPLE,
                        accessibilityLabel = "Open Saved People",
                        onClick = onOpenSavedPeople
                    )
                }

                else -> {
                    Text(
                        text = currentMode.displayName,
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraPermissionScreen(
    title: String,
    onRequestPermission: () -> Unit,
    onBack: () -> Unit,
    voiceController: VoiceController?,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    VisionAssistanceScaffold(
        title = title,
        subtitle = "Camera permission needed",
        onBack = onBack,
        backLabel = "Back to Home",
        modifier = modifier,
        bottomContent = {
            VisionHomeAndVoiceBar(
                onHomeClick = onBack,
                voiceController = voiceController
            )
        }
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
            color = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(VisionEyeTokens.CardPaddingHorizontal),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Allow camera access",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.primaryText,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = "VisionEye needs rear camera access to run $title.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.supportingText
                )
                VisionPrimaryButton(
                    text = "Allow camera access",
                    onClick = onRequestPermission
                )
            }
        }
    }
}

/**
 * Low-vision and development bounding-box overlay preserving coordinate mapping.
 */
@Composable
internal fun DetectionOverlay(
    detections: List<Detection>,
    streamWidth: Int,
    streamHeight: Int,
    selectedAlerts: List<AlertCandidate> = emptyList(),
    leftZoneBoundary: Float = 0.33f,
    rightZoneBoundary: Float = 0.67f,
    showZoneGuides: Boolean = false,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .clearAndSetSemantics {}
    ) {
        val viewW = size.width
        val viewH = size.height

        val effectiveStreamW = if (streamWidth > 0) streamWidth.toFloat() else 480f
        val effectiveStreamH = if (streamHeight > 0) streamHeight.toFloat() else 640f

        if (showZoneGuides) {
            val (leftTopX, _) = PreviewCoordinateMapper.mapPointToView(
                normX = leftZoneBoundary,
                normY = 0f,
                viewWidth = viewW,
                viewHeight = viewH,
                streamWidth = effectiveStreamW,
                streamHeight = effectiveStreamH
            )
            val (rightTopX, _) = PreviewCoordinateMapper.mapPointToView(
                normX = rightZoneBoundary,
                normY = 0f,
                viewWidth = viewW,
                viewHeight = viewH,
                streamWidth = effectiveStreamW,
                streamHeight = effectiveStreamH
            )
            val guideColor = PaletteAmberPrimary.copy(alpha = 0.35f)
            drawLine(
                color = guideColor,
                start = Offset(leftTopX, 0f),
                end = Offset(leftTopX, viewH),
                strokeWidth = 1.5.dp.toPx()
            )
            drawLine(
                color = guideColor,
                start = Offset(rightTopX, 0f),
                end = Offset(rightTopX, viewH),
                strokeWidth = 1.5.dp.toPx()
            )
        }

        detections.forEach { det ->
            val boxToDraw = det.smoothedBoundingBox ?: det.boundingBox
            val viewRect = PreviewCoordinateMapper.mapBoxToView(
                box = boxToDraw,
                viewWidth = viewW,
                viewHeight = viewH,
                streamWidth = effectiveStreamW,
                streamHeight = effectiveStreamH
            )

            drawRect(
                color = PaletteAmberPrimary,
                topLeft = Offset(viewRect.left, viewRect.top),
                size = Size(viewRect.width, viewRect.height),
                style = Stroke(width = 3.dp.toPx())
            )

            val matchingAlert = if (det.trackId != null) {
                selectedAlerts.find { it.trackId == det.trackId }
            } else {
                selectedAlerts.find {
                    it.className.equals(det.className, ignoreCase = true) && it.position == det.position
                }
            }
            val trackPrefix = det.trackId?.let { "#$it " } ?: ""
            val proximityBadge = matchingAlert?.let { " ${it.proximity.name}" } ?: ""
            val labelText = "$trackPrefix${det.className} ${(det.confidence * 100).toInt()}% ${det.position.name}$proximityBadge"
            val textLayoutResult = textMeasurer.measure(
                text = labelText,
                style = TextStyle(
                    color = PaletteObsidianBackground,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            )

            val badgePadHorizontal = 6.dp.toPx()
            val badgePadVertical = 3.dp.toPx()
            val badgeWidth = textLayoutResult.size.width + badgePadHorizontal * 2
            val badgeHeight = textLayoutResult.size.height + badgePadVertical * 2

            val badgeLeft = viewRect.left.coerceIn(0f, (viewW - badgeWidth).coerceAtLeast(0f))
            val badgeTop = if (viewRect.top >= badgeHeight) {
                viewRect.top - badgeHeight
            } else {
                viewRect.top
            }

            drawRoundRect(
                color = PaletteAmberPrimary,
                topLeft = Offset(badgeLeft, badgeTop),
                size = Size(badgeWidth, badgeHeight),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            )

            drawText(
                textLayoutResult = textLayoutResult,
                topLeft = Offset(
                    badgeLeft + badgePadHorizontal,
                    badgeTop + badgePadVertical
                )
            )
        }
    }
}

@Composable
internal fun PathMaskOverlay(
    mask: PathSegmentationMask,
    streamWidth: Int,
    streamHeight: Int,
    modifier: Modifier = Modifier
) {
    if (mask.width <= 0 || mask.height <= 0 || mask.classes.size < mask.width * mask.height) return

    val maskImage = remember(mask) {
        val pixels = IntArray(mask.classes.size)
        for (i in mask.classes.indices) {
            pixels[i] = when (mask.classes[i]) {
                PathSegmentationMask.CLASS_FLOOR,
                PathSegmentationMask.CLASS_SIDEWALK -> 0x6600E676 // Translucent green for floor and sidewalk
                PathSegmentationMask.CLASS_ROAD -> 0x66AA00FF     // Translucent purple for road
                else -> 0x00000000                                // Transparent
            }
        }
        Bitmap.createBitmap(pixels, mask.width, mask.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .clearAndSetSemantics {}
    ) {
        val viewW = size.width
        val viewH = size.height
        val effectiveStreamW = if (streamWidth > 0) streamWidth.toFloat() else 480f
        val effectiveStreamH = if (streamHeight > 0) streamHeight.toFloat() else 640f

        val (leftF, topF) = PreviewCoordinateMapper.mapPointToView(
            normX = 0f,
            normY = 0f,
            viewWidth = viewW,
            viewHeight = viewH,
            streamWidth = effectiveStreamW,
            streamHeight = effectiveStreamH
        )
        val (rightF, bottomF) = PreviewCoordinateMapper.mapPointToView(
            normX = 1f,
            normY = 1f,
            viewWidth = viewW,
            viewHeight = viewH,
            streamWidth = effectiveStreamW,
            streamHeight = effectiveStreamH
        )
        val dstW = (rightF - leftF).roundToInt().coerceAtLeast(1)
        val dstH = (bottomF - topF).roundToInt().coerceAtLeast(1)

        drawImage(
            image = maskImage,
            dstOffset = IntOffset(leftF.roundToInt(), topF.roundToInt()),
            dstSize = IntSize(dstW, dstH),
            filterQuality = FilterQuality.None
        )
    }
}

private fun isTerminalModelFailure(statusCode: DetectorStatusCode): Boolean =
    statusCode == DetectorStatusCode.MODEL_MISSING ||
        statusCode == DetectorStatusCode.MODEL_LOAD_ERROR ||
        statusCode == DetectorStatusCode.MODEL_SCHEMA_MISMATCH ||
        statusCode == DetectorStatusCode.CLOSED

private fun findHostActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
