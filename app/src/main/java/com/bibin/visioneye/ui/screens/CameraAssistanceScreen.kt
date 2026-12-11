package com.bibin.visioneye.ui.screens

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.PreviewCoordinateMapper
import com.bibin.visioneye.ai.PreviewScaleMode
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraSessionLifecycleState
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.GlobalCameraState
import com.bibin.visioneye.camera.source.ActiveCameraConsumer
import com.bibin.visioneye.camera.source.CameraSessionCoordinator
import com.bibin.visioneye.camera.source.GlobalCameraSource
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcSessionState
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.currency.CurrencyDenomination
import com.bibin.visioneye.currency.CurrencyState
import com.bibin.visioneye.fusion.decision.AlertCandidate
import com.bibin.visioneye.people.PeopleState
import com.bibin.visioneye.read.ReadState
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
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraState by cameraController.state.collectAsState()
    val diagnostics by cameraController.diagnostics.collectAsState()
    val yoloState by cameraController.yoloState.collectAsState()
    val globalCameraState by cameraController.globalCameraState.collectAsState()
    val uvcState by cameraController.uvcState.collectAsState()
    val readState by cameraController.readState.collectAsState()
    val peopleState by cameraController.peopleState.collectAsState()
    val currencyState by cameraController.currencyState.collectAsState()

    val activeConsumer = remember(currentMode) {
        CameraSessionCoordinator.consumerForMode(currentMode)
    }

    var showDebugOverlay by remember { mutableStateOf(true) }
    var phonePreviewSurfaceProvider by remember {
        mutableStateOf<androidx.camera.core.Preview.SurfaceProvider?>(null)
    }

    val screenTitle = when (currentMode) {
        VisionMode.NAVIGATE -> "Obstacle Detection"
        VisionMode.READ -> "Read Text"
        VisionMode.CURRENCY -> "Identify Money"
        VisionMode.PEOPLE -> "Recognize People"
        else -> currentMode.displayName
    }

    fun exitToHome() {
        cameraController.stopCameraSession()
        onStopCamera()
    }

    DisposableEffect(currentMode, showDebugOverlay, voiceController) {
        val screenContext = when (currentMode) {
            VisionMode.NAVIGATE -> VoiceScreenContext.CAMERA_NAVIGATE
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
                onToggleOverlay = { showDebugOverlay = !showDebugOverlay }
            )
            voiceController.registry.registerAll(actions)
        }
        onDispose {
            voiceController?.registry?.unregisterForContext(screenContext)
        }
    }

    var hasCameraPermission by remember {
        mutableStateOf(cameraController.checkCameraPermission())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted) {
            cameraController.startCameraSession(activeConsumer, lifecycleOwner, phonePreviewSurfaceProvider)
        }
    }

    BackHandler {
        exitToHome()
    }

    DisposableEffect(lifecycleOwner, activeConsumer, hasCameraPermission) {
        val observer = LifecycleEventObserver { _, event ->
            if (hasCameraPermission) {
                when (event) {
                    Lifecycle.Event.ON_STOP -> cameraController.handleAppBackgroundStop()
                    Lifecycle.Event.ON_START -> cameraController.handleAppForegroundStart()
                    Lifecycle.Event.ON_RESUME -> {
                        hasCameraPermission = cameraController.checkCameraPermission()
                    }
                    else -> Unit
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (hasCameraPermission) {
            cameraController.startCameraSession(activeConsumer, lifecycleOwner, phonePreviewSurfaceProvider)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.stopCameraSession()
        }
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

    val isSelectedSourceSupported = globalCameraState.selectedSource == GlobalCameraSource.PHONE_CAMERA ||
        activeConsumer.supportsDirectUvc
    if (!isSelectedSourceSupported) {
        UnsupportedCameraSourceScreen(
            title = screenTitle,
            onReturnHome = ::exitToHome,
            voiceController = voiceController,
            modifier = modifier
        )
        return
    }

    val useDirectUvc = activeConsumer.supportsDirectUvc &&
        globalCameraState.selectedSource == GlobalCameraSource.USB_WEBCAM
    val isLiveSessionActive = globalCameraState.lifecycleState == CameraSessionLifecycleState.ACTIVE

    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 1. Live Camera Preview + Preserved Detection Overlay (routed strictly via GlobalCameraSource)
            if (useDirectUvc) {
                val uvcStreamW = uvcState.frameMetadata.width.takeIf { it > 0 }
                    ?: uvcState.negotiatedResolution?.width?.takeIf { it > 0 }
                    ?: uvcState.requestedResolution.width
                val uvcStreamH = uvcState.frameMetadata.height.takeIf { it > 0 }
                    ?: uvcState.negotiatedResolution?.height?.takeIf { it > 0 }
                    ?: uvcState.requestedResolution.height

                var directUvcViewRef by remember { mutableStateOf<android.view.View?>(null) }
                DisposableEffect(Unit) {
                    onDispose {
                        directUvcViewRef?.let { view ->
                            cameraController.detachDirectUvcPreviewView(view)
                        }
                        directUvcViewRef = null
                    }
                }

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                ) {
                    val streamAspect = uvcStreamW.toFloat() / uvcStreamH.toFloat()
                    val boxAspect = if (maxHeight > 0.dp) maxWidth / maxHeight else streamAspect
                    val (fittedW, fittedH) = if (boxAspect > streamAspect) {
                        (maxHeight * streamAspect) to maxHeight
                    } else {
                        maxWidth to (maxWidth / streamAspect)
                    }

                    Box(
                        modifier = Modifier
                            .size(fittedW, fittedH)
                            .align(Alignment.Center)
                    ) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                cameraController.createDirectUvcPreviewView(ctx).also {
                                    directUvcViewRef = it
                                }
                            }
                        )
                    }

                    val showUvcOverlay = showDebugOverlay &&
                        isLiveSessionActive &&
                        !globalCameraState.isPausedByUser &&
                        uvcState.sessionState.isLiveVideoActive &&
                        !uvcState.isStreamStalled &&
                        yoloState.isReady &&
                        yoloState.detections.isNotEmpty()
                    if (showUvcOverlay) {
                        DetectionOverlay(
                            detections = yoloState.detections,
                            streamWidth = uvcStreamW,
                            streamHeight = uvcStreamH,
                            selectedAlerts = yoloState.activeHazards,
                            scaleMode = PreviewScaleMode.FIT_CENTER,
                            preserveSourceAspect = true,
                            isMirrored = false
                        )
                    }

                    if (globalCameraState.isPausedByUser || !uvcState.sessionState.isLiveVideoActive || uvcState.isStreamStalled) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(colors.background.copy(alpha = 0.94f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = when {
                                    globalCameraState.isPausedByUser -> "Assistance paused"
                                    uvcState.sessionState == UvcSessionState.DISCONNECTED ->
                                        "Camera unavailable"
                                    uvcState.sessionState == UvcSessionState.PERMISSION_REQUIRED ||
                                        uvcState.sessionState == UvcSessionState.WAITING_USB_PERMISSION ->
                                        "Waiting for permission"
                                    uvcState.sessionState == UvcSessionState.WAITING_FOR_FIRST_FRAME ->
                                        "Waiting for camera"
                                    else -> globalCameraState.userStatusMessage
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.supportingText,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 24.dp)
                            )
                        }
                    }
                }
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PreviewView(ctx).apply {
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
                            phonePreviewSurfaceProvider = this.surfaceProvider
                            cameraController.startCameraSession(
                                consumer = activeConsumer,
                                lifecycleOwner = lifecycleOwner,
                                surfaceProvider = this.surfaceProvider
                            )
                        }
                    },
                    update = { previewView ->
                        phonePreviewSurfaceProvider = previewView.surfaceProvider
                        if (!globalCameraState.isPausedByUser && cameraState is CameraState.Idle) {
                            cameraController.startCameraSession(
                                consumer = activeConsumer,
                                lifecycleOwner = lifecycleOwner,
                                surfaceProvider = previewView.surfaceProvider
                            )
                        }
                    }
                )

                if (currentMode == VisionMode.NAVIGATE && globalCameraState.isPausedByUser) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(colors.background.copy(alpha = 0.94f))
                    )
                }

                // 2. Preserved CameraX detection overlays for low-vision & visual debugging
                if (showDebugOverlay) {
                    if (currentMode == VisionMode.NAVIGATE &&
                        !globalCameraState.isPausedByUser &&
                        isLiveSessionActive &&
                        yoloState.isReady &&
                        yoloState.detections.isNotEmpty()
                    ) {
                        DetectionOverlay(
                            detections = yoloState.detections,
                            streamWidth = diagnostics.imageWidth,
                            streamHeight = diagnostics.imageHeight,
                            selectedAlerts = yoloState.activeHazards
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
            }

            // 3. Structured non-overlapping accessible HUD layout
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(
                        horizontal = VisionEyeTokens.ScreenHorizontalPadding,
                        vertical = VisionEyeTokens.ScreenVerticalPadding
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header with Back button and live status chip
                Surface(
                    shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                    color = colors.background.copy(alpha = 0.90f)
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
                                val (statusText, severity) = if (currentMode == VisionMode.NAVIGATE) {
                                    when (globalCameraState.lifecycleState) {
                                        CameraSessionLifecycleState.PAUSED -> "Paused" to VisionStatusSeverity.NEUTRAL
                                        CameraSessionLifecycleState.ACTIVE -> "Active" to VisionStatusSeverity.SUCCESS
                                        CameraSessionLifecycleState.INITIALIZING,
                                        CameraSessionLifecycleState.WAITING_FOR_FRAMES -> "Starting" to VisionStatusSeverity.WARNING
                                        CameraSessionLifecycleState.WAITING_FOR_PERMISSION -> "Permission" to VisionStatusSeverity.WARNING
                                        CameraSessionLifecycleState.UNAVAILABLE,
                                        CameraSessionLifecycleState.ERROR,
                                        CameraSessionLifecycleState.UNSUPPORTED_SOURCE -> "Unavailable" to VisionStatusSeverity.ERROR
                                        CameraSessionLifecycleState.IDLE -> "Ready" to VisionStatusSeverity.NEUTRAL
                                    }
                                } else {
                                    when (cameraState) {
                                        is CameraState.Streaming -> "Live" to VisionStatusSeverity.SUCCESS
                                        is CameraState.Initializing -> "Starting" to VisionStatusSeverity.WARNING
                                        is CameraState.Error -> "Error" to VisionStatusSeverity.ERROR
                                        is CameraState.Paused -> "Paused" to VisionStatusSeverity.NEUTRAL
                                        else -> "Ready" to VisionStatusSeverity.NEUTRAL
                                    }
                                }
                                VisionStatusIndicator(
                                    text = statusText,
                                    severity = severity
                                )
                            }
                        )
                    }
                }

                // Bottom structured scrollable controls pinned toward bottom without ever overlapping header
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.Bottom
                ) {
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
                            globalCameraState = globalCameraState,
                            readState = readState,
                            currencyState = currencyState,
                            peopleState = peopleState,
                            showDebugOverlay = showDebugOverlay,
                            onToggleOverlay = { showDebugOverlay = !showDebugOverlay },
                            onCapturePageNow = { cameraController.capturePageNow() },
                            onScanAgain = { cameraController.scanAgain() },
                            onOpenSavedPeople = onOpenSavedPeople,
                            onPauseAssistance = { cameraController.pauseAssistance() },
                            onResumeAssistance = { cameraController.resumeAssistance() },
                            onRequestUsbPermission = { cameraController.requestUsbPermission() },
                            onRetryCamera = { cameraController.retryCamera() }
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
}

@Composable
private fun ModeResultAndActionPanel(
    currentMode: VisionMode,
    cameraState: CameraState,
    yoloState: YoloDebugState,
    globalCameraState: GlobalCameraState,
    readState: ReadState,
    currencyState: CurrencyState,
    peopleState: PeopleState,
    showDebugOverlay: Boolean,
    onToggleOverlay: () -> Unit,
    onCapturePageNow: () -> Unit,
    onScanAgain: () -> Unit,
    onOpenSavedPeople: () -> Unit,
    onPauseAssistance: () -> Unit,
    onResumeAssistance: () -> Unit,
    onRequestUsbPermission: () -> Unit,
    onRetryCamera: () -> Unit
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
            if (cameraState is CameraState.Error &&
                !(currentMode == VisionMode.NAVIGATE && globalCameraState.selectedSource == GlobalCameraSource.USB_WEBCAM)
            ) {
                Text(
                    text = "Camera unavailable",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.emergencyAccent,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = "Try restarting the camera.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primaryText
                )
                if (currentMode == VisionMode.NAVIGATE) {
                    VisionSecondaryButton(
                        text = "Retry camera",
                        iconType = VisionIconType.RETRY,
                        onClick = onRetryCamera
                    )
                }
                return@Column
            }

            when (currentMode) {
                VisionMode.NAVIGATE -> {
                    val relevantObservation = when {
                        globalCameraState.isPausedByUser -> "Assistance paused"
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.ACTIVE ->
                            yoloState.activeHazards.firstOrNull()?.message ?: "Monitoring active"
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.INITIALIZING ||
                            globalCameraState.lifecycleState == CameraSessionLifecycleState.WAITING_FOR_FRAMES ->
                            "Starting assistance"
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.WAITING_FOR_PERMISSION ->
                            "Waiting for permission"
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.ERROR &&
                            globalCameraState.userStatusMessage.contains("image", ignoreCase = true) ->
                            "Unable to process images"
                        else -> "Camera unavailable"
                    }
                    Text(
                        text = relevantObservation,
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )

                    val statusDetail = when {
                        globalCameraState.isPausedByUser -> "Camera and obstacle alerts are paused."
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.ACTIVE -> "Monitoring active"
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.INITIALIZING ||
                            globalCameraState.lifecycleState == CameraSessionLifecycleState.WAITING_FOR_FRAMES ->
                            "Starting assistance"
                        globalCameraState.lifecycleState == CameraSessionLifecycleState.WAITING_FOR_PERMISSION ->
                            "Waiting for permission"
                        else -> relevantObservation
                    }
                    Text(
                        text = statusDetail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )

                    // Primary Pause / Resume action
                    VisionPrimaryButton(
                        text = if (globalCameraState.isPausedByUser) "Resume assistance" else "Pause assistance",
                        iconType = if (globalCameraState.isPausedByUser) VisionIconType.OBSTACLE_DETECTION else VisionIconType.BACK,
                        onClick = if (globalCameraState.isPausedByUser) onResumeAssistance else onPauseAssistance
                    )

                    // Simple recovery actions only when permission or connection fails
                    if (!globalCameraState.isPausedByUser) {
                        if (globalCameraState.selectedSource == GlobalCameraSource.USB_WEBCAM &&
                            globalCameraState.lifecycleState == CameraSessionLifecycleState.WAITING_FOR_PERMISSION
                        ) {
                            VisionSecondaryButton(
                                text = "Allow permission",
                                iconType = VisionIconType.RETRY,
                                onClick = onRequestUsbPermission
                            )
                        }
                        if (globalCameraState.lifecycleState == CameraSessionLifecycleState.UNAVAILABLE ||
                            globalCameraState.lifecycleState == CameraSessionLifecycleState.ERROR ||
                            globalCameraState.lifecycleState == CameraSessionLifecycleState.WAITING_FOR_PERMISSION
                        ) {
                            VisionSecondaryButton(
                                text = "Retry camera",
                                iconType = VisionIconType.RETRY,
                                onClick = onRetryCamera
                            )
                        }
                    }

                    if (yoloState.isReady && !globalCameraState.isPausedByUser) {
                        VisionSecondaryButton(
                            text = if (showDebugOverlay) "Hide visual boxes" else "Show visual boxes",
                            onClick = onToggleOverlay,
                            accessibilityLabel = "Toggle visual detection boxes. Currently ${if (showDebugOverlay) "shown" else "hidden"}."
                        )
                    }
                }

                VisionMode.READ -> {
                    val statusHeading = when (readState) {
                        is ReadState.Searching -> "Searching for printed text"
                        is ReadState.PageDetected -> "Page detected — hold steady"
                        is ReadState.PageBoundaryNotDetected -> "Page boundary not clear"
                        is ReadState.Capturing -> "Capturing page"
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
                    val detailText = when (readState) {
                        is ReadState.Searching -> "Align a page, sign, or label in front of the camera."
                        is ReadState.PageDetected -> "Hold steady for capture, or select Capture page."
                        is ReadState.PageBoundaryNotDetected -> readState.message
                        is ReadState.Capturing -> "Taking high-resolution photo."
                        is ReadState.ProcessingOcr -> "Extracting text from image."
                        is ReadState.Reading -> readState.currentChunk
                        is ReadState.Completed -> "Select Scan again to read another page."
                        is ReadState.Error -> readState.message
                    }
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.supportingText
                    )

                    if (readState is ReadState.Searching ||
                        readState is ReadState.PageDetected ||
                        readState is ReadState.PageBoundaryNotDetected
                    ) {
                        VisionPrimaryButton(
                            text = "Capture page",
                            iconType = VisionIconType.READ_TEXT,
                            onClick = onCapturePageNow
                        )
                    }
                    if (readState is ReadState.PageBoundaryNotDetected ||
                        readState is ReadState.Completed ||
                        readState is ReadState.Error
                    ) {
                        VisionSecondaryButton(
                            text = "Scan again",
                            iconType = VisionIconType.RETRY,
                            onClick = onScanAgain
                        )
                    }
                }

                VisionMode.CURRENCY -> {
                    val resultText = if (currencyState.isConfirmed && currencyState.confirmedDenominations.isNotEmpty()) {
                        CurrencyDenomination.formatSpokenAnnouncement(currencyState.confirmedDenominations)
                    } else if (currencyState.isReady) {
                        "Hold banknote flat in view"
                    } else {
                        currencyState.statusMessage
                    }
                    Text(
                        text = resultText,
                        style = MaterialTheme.typography.titleLarge,
                        color = if (currencyState.isConfirmed) colors.successAccent else colors.primaryText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    Text(
                        text = "Supports Indian Rupee banknotes (10 to 500).",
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
internal fun UnsupportedCameraSourceScreen(
    title: String,
    onReturnHome: () -> Unit,
    voiceController: VoiceController?,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    VisionAssistanceScaffold(
        title = title,
        subtitle = "Selected camera not supported here",
        onBack = onReturnHome,
        backLabel = "Return Home",
        modifier = modifier,
        bottomContent = {
            VisionHomeAndVoiceBar(
                onHomeClick = onReturnHome,
                voiceController = voiceController
            )
        }
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
            color = colors.surface,
            border = BorderStroke(VisionEyeTokens.BorderWidthStandard, colors.border)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(VisionEyeTokens.CardPaddingHorizontal),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Camera not supported in this mode",
                    style = MaterialTheme.typography.titleLarge,
                    color = colors.primaryText,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = "This mode does not support the selected camera yet. Return Home to use the phone camera.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.supportingText,
                    modifier = Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    }
                )
                VisionPrimaryButton(
                    text = "Return Home",
                    iconType = VisionIconType.HOME,
                    onClick = onReturnHome
                )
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
    scaleMode: PreviewScaleMode = PreviewScaleMode.FILL_CENTER,
    preserveSourceAspect: Boolean = false,
    isMirrored: Boolean = false,
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier.fillMaxSize()) {
        val viewW = size.width
        val viewH = size.height

        val effectiveStreamW = if (streamWidth > 0) streamWidth.toFloat() else 480f
        val effectiveStreamH = if (streamHeight > 0) streamHeight.toFloat() else 640f

        detections.forEach { det ->
            val viewRect = PreviewCoordinateMapper.mapBoxToView(
                box = det.boundingBox,
                viewWidth = viewW,
                viewHeight = viewH,
                streamWidth = effectiveStreamW,
                streamHeight = effectiveStreamH,
                scaleMode = scaleMode,
                preserveSourceAspect = preserveSourceAspect,
                isMirrored = isMirrored
            )

            drawRect(
                color = PaletteAmberPrimary,
                topLeft = Offset(viewRect.left, viewRect.top),
                size = Size(viewRect.width, viewRect.height),
                style = Stroke(width = 3.dp.toPx())
            )

            val matchingAlert = selectedAlerts.find {
                it.className.equals(det.className, ignoreCase = true) && it.position == det.position
            }
            val proximityBadge = matchingAlert?.let { " ${it.proximity.name}" } ?: ""
            val labelText = "${det.className} ${(det.confidence * 100).toInt()}% ${det.position.name}$proximityBadge"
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
