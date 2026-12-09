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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.ai.PerceptionHealthState
import com.bibin.visioneye.ai.PreviewCoordinateMapper
import com.bibin.visioneye.ai.PreviewScaleMode
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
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
    val perceptionHealth by cameraController.perceptionHealth.collectAsState()
    val readState by cameraController.readState.collectAsState()
    val peopleState by cameraController.peopleState.collectAsState()
    val currencyState by cameraController.currencyState.collectAsState()

    var showDebugOverlay by remember { mutableStateOf(true) }

    val screenTitle = when (currentMode) {
        VisionMode.NAVIGATE -> "Obstacle Detection"
        VisionMode.READ -> "Read Text"
        VisionMode.CURRENCY -> "Identify Money"
        VisionMode.PEOPLE -> "Recognize People"
        else -> currentMode.displayName
    }

    fun exitToHome() {
        cameraController.stopCamera()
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
            cameraController.startCamera()
        }
    }

    BackHandler {
        exitToHome()
    }

    DisposableEffect(lifecycleOwner) {
        onDispose {
            cameraController.unbindCamera()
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

    Surface(
        modifier = modifier.fillMaxSize(),
        color = colors.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 1. Live CameraX preview
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        implementationMode = PreviewView.ImplementationMode.PERFORMANCE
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
                val navOverlayHealthy = perceptionHealth.state == PerceptionHealthState.OPERATIONAL ||
                    perceptionHealth.state == PerceptionHealthState.DEGRADED
                if (currentMode == VisionMode.NAVIGATE &&
                    navOverlayHealthy &&
                    yoloState.isReady &&
                    yoloState.detections.isNotEmpty()
                ) {
                    DetectionOverlay(
                        detections = yoloState.detections,
                        streamWidth = diagnostics.imageWidth,
                        streamHeight = diagnostics.imageHeight,
                        selectedAlerts = yoloState.selectedAlerts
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
                                val (statusText, severity) = when (cameraState) {
                                    is CameraState.Streaming -> "Live" to VisionStatusSeverity.SUCCESS
                                    is CameraState.Initializing -> "Starting" to VisionStatusSeverity.WARNING
                                    is CameraState.Error -> "Error" to VisionStatusSeverity.ERROR
                                    is CameraState.Paused -> "Paused" to VisionStatusSeverity.NEUTRAL
                                    else -> "Ready" to VisionStatusSeverity.NEUTRAL
                                }
                                VisionStatusIndicator(
                                    text = statusText,
                                    severity = severity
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
                        perceptionHealth = perceptionHealth,
                        readState = readState,
                        currencyState = currencyState,
                        peopleState = peopleState,
                        showDebugOverlay = showDebugOverlay,
                        onToggleOverlay = { showDebugOverlay = !showDebugOverlay },
                        onCapturePageNow = { cameraController.capturePageNow() },
                        onScanAgain = { cameraController.scanAgain() },
                        onOpenSavedPeople = onOpenSavedPeople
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
    perceptionHealth: PerceptionHealthSnapshot,
    readState: ReadState,
    currencyState: CurrencyState,
    peopleState: PeopleState,
    showDebugOverlay: Boolean,
    onToggleOverlay: () -> Unit,
    onCapturePageNow: () -> Unit,
    onScanAgain: () -> Unit,
    onOpenSavedPeople: () -> Unit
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
                return@Column
            }

            when (currentMode) {
                VisionMode.NAVIGATE -> {
                    val primaryAlert = when (perceptionHealth.state) {
                        PerceptionHealthState.OPERATIONAL ->
                            yoloState.selectedAlerts.firstOrNull()?.message ?: "Scanning ahead"
                        PerceptionHealthState.DEGRADED ->
                            yoloState.selectedAlerts.firstOrNull()?.message ?: "Obstacle detection slowed"
                        PerceptionHealthState.WAITING_FOR_FRAMES,
                        PerceptionHealthState.INITIALIZING -> "Starting obstacle detection"
                        PerceptionHealthState.STALE,
                        PerceptionHealthState.UNAVAILABLE,
                        PerceptionHealthState.ERROR,
                        PerceptionHealthState.INACTIVE -> "Obstacle detection paused or unavailable"
                    }
                    Text(
                        text = primaryAlert,
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                    val supportingNotice = when (perceptionHealth.state) {
                        PerceptionHealthState.OPERATIONAL,
                        PerceptionHealthState.DEGRADED -> if (yoloState.detections.isNotEmpty()) {
                            "${yoloState.detections.size} object(s) detected in view"
                        } else {
                            "Point rear camera forward"
                        }
                        else -> perceptionHealth.reason
                    }
                    Text(
                        text = supportingNotice,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.supportingText
                    )
                    if (yoloState.isReady) {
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
