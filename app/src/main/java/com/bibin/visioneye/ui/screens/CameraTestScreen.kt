package com.bibin.visioneye.ui.screens

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.ai.PerceptionHealthState
import com.bibin.visioneye.ai.PreviewScaleMode
import com.bibin.visioneye.ai.benchmark.BenchmarkLifecycleState
import com.bibin.visioneye.ai.benchmark.BenchmarkUiState
import com.bibin.visioneye.ai.benchmark.LatencyDistributionSnapshot
import com.bibin.visioneye.ai.benchmark.SchedulerBenchmarkMode
import com.bibin.visioneye.camera.ActiveCameraSessionInfo
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.BoundedPipelineMetrics
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.UvcCapabilityResolver
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcResolution
import com.bibin.visioneye.camera.uvc.UvcSessionState
import com.bibin.visioneye.ui.components.VisionAssistanceScaffold
import com.bibin.visioneye.ui.components.VisionErrorState
import com.bibin.visioneye.ui.components.VisionIconType
import com.bibin.visioneye.ui.components.VisionPrimaryButton
import com.bibin.visioneye.ui.components.VisionSecondaryButton
import com.bibin.visioneye.ui.components.VisionStatusIndicator
import com.bibin.visioneye.ui.components.VisionStatusSeverity
import com.bibin.visioneye.ui.theme.VisionEyeTheme
import com.bibin.visioneye.ui.theme.VisionEyeTokens
import java.util.Locale

/**
 * Debug-only diagnostic screen for evaluating USB OTG webcam compatibility through
 * Android USB Host, Camera2, and CameraX without altering production camera defaults.
 */
@Composable
fun CameraTestScreen(
    cameraController: CameraController,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val lifecycleOwner = LocalLifecycleOwner.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current

    val cameraState by cameraController.state.collectAsState()
    val frameDiagnostics by cameraController.diagnostics.collectAsState()
    val yoloState by cameraController.yoloState.collectAsState()
    val perceptionHealth by cameraController.perceptionHealth.collectAsState()
    val usbDiagnostics by cameraController.usbDiagnostics.collectAsState()
    val hardwareSnapshot by cameraController.cameraHardwareSnapshot.collectAsState()
    val activeSession by cameraController.activeSessionInfo.collectAsState()
    val feasibilityState by cameraController.externalFeasibilityState.collectAsState()
    val uvcState by cameraController.uvcState.collectAsState()
    val uvcInferenceMetrics by cameraController.uvcPipelineMetrics.collectAsState()
    val benchmarkState by cameraController.benchmarkState.collectAsState()

    var selectedSource by remember { mutableStateOf(CameraSourceType.PHONE_BACK) }
    var selectedExternalId by remember { mutableStateOf<String?>(null) }
    var selectedProfile by remember { mutableStateOf(CameraUseCaseProfile.PREVIEW_AND_ANALYSIS) }
    var selectedUvcResolution by remember { mutableStateOf(UvcResolution.DEFAULT_CONSERVATIVE) }
    var enableObjectDetection by remember { mutableStateOf(false) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
    var reportCopied by remember { mutableStateOf(false) }
    var benchmarkReportCopied by remember { mutableStateOf(false) }
    var hasCameraPermission by remember {
        mutableStateOf(cameraController.checkCameraPermission())
    }

    LaunchedEffect(usbDiagnostics.lastUpdatedAtMs) {
        cameraController.refreshDiagnosticUvcDevices()
    }

    LaunchedEffect(selectedSource, uvcState) {
        cameraController.syncDirectUvcDiagnosticState(selectedSource, uvcState)
    }

    LaunchedEffect(
        selectedSource,
        enableObjectDetection,
        uvcState.sessionState,
        uvcState.sessionGeneration
    ) {
        if (selectedSource == CameraSourceType.DIRECT_UVC &&
            (uvcState.sessionState == UvcSessionState.DISCONNECTED ||
                uvcState.sessionState == UvcSessionState.ERROR ||
                uvcState.sessionState == UvcSessionState.IDLE) &&
            enableObjectDetection
        ) {
            enableObjectDetection = false
            cameraController.setDiagnosticObjectDetectionEnabled(false)
        }
    }

    LaunchedEffect(uvcState.supportedResolutions, uvcState.requestedResolution) {
        val allowed = UvcCapabilityResolver.selectableResolutions(uvcState)
        if (allowed.none { it.width == selectedUvcResolution.width && it.height == selectedUvcResolution.height }) {
            selectedUvcResolution = if (allowed.any {
                    it.width == uvcState.requestedResolution.width && it.height == uvcState.requestedResolution.height
                }
            ) {
                uvcState.requestedResolution
            } else {
                allowed.firstOrNull {
                    it.width == UvcResolution.DEFAULT_CONSERVATIVE.width &&
                        it.height == UvcResolution.DEFAULT_CONSERVATIVE.height
                } ?: allowed.last()
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted) {
            cameraController.refreshCameraDiagnostics()
            cameraController.refreshDiagnosticUvcDevices()
        }
    }

    fun startSelectedPreview(sourceOverride: CameraSourceType = selectedSource) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (sourceOverride == CameraSourceType.DIRECT_UVC) {
            // Enforce single active camera source via centralized CameraController
            enableObjectDetection = false
            cameraController.stopDiagnosticPreview()
            cameraController.startDiagnosticUvcPreview(selectedUvcResolution)
            return
        }

        // Stop Direct UVC before binding any CameraX source
        cameraController.stopDiagnosticUvcPreview()
        val targetExtId = if (sourceOverride == CameraSourceType.EXTERNAL_USB) {
            selectedExternalId ?: hardwareSnapshot.externalCameraXIds.firstOrNull()
        } else {
            null
        }
        cameraController.startDiagnosticPreview(
            lifecycleOwner = lifecycleOwner,
            surfaceProvider = previewViewRef?.surfaceProvider,
            source = sourceOverride,
            externalCameraId = targetExtId,
            profile = selectedProfile,
            enableObjectDetection = enableObjectDetection
        )
    }

    fun exitScreen() {
        cameraController.cancelBenchmark()
        enableObjectDetection = false
        cameraController.setDiagnosticObjectDetectionEnabled(false)
        cameraController.stopDiagnosticMonitoring()
        onBack()
    }

    DisposableEffect(lifecycleOwner) {
        cameraController.startDiagnosticMonitoring()
        cameraController.refreshBenchmarkTelemetry()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasCameraPermission = cameraController.checkCameraPermission()
                cameraController.refreshCameraDiagnostics()
                cameraController.refreshDiagnosticUvcDevices()
                cameraController.refreshBenchmarkTelemetry()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.cancelBenchmark()
            cameraController.stopDiagnosticMonitoring()
        }
    }

    BackHandler {
        exitScreen()
    }

    VisionAssistanceScaffold(
        title = "Camera Test",
        subtitle = "USB webcam feasibility diagnostics",
        onBack = ::exitScreen,
        backLabel = "Back",
        modifier = modifier
    ) {
        // 1. Objective feasibility status
        FeasibilityStatusSection(
            feasibilityState = feasibilityState,
            selectedSource = selectedSource,
            uvcState = uvcState
        )

        // 2. Refresh device information
        VisionSecondaryButton(
            text = "Refresh device information",
            iconType = VisionIconType.RETRY,
            onClick = {
                reportCopied = false
                hasCameraPermission = cameraController.checkCameraPermission()
                cameraController.refreshCameraDiagnostics()
                cameraController.refreshDiagnosticUvcDevices()
            }
        )

        // 3. USB Host & Device Diagnostics
        UsbConnectionSection(
            usbSnapshot = usbDiagnostics,
            onRequestPermission = { deviceName ->
                cameraController.requestUsbDevicePermission(deviceName)
            }
        )

        // 4. Camera2 & CameraX Enumeration
        CameraEnumerationSection(
            hardwareSnapshot = hardwareSnapshot,
            selectedExternalId = selectedExternalId,
            onSelectExternalId = { selectedExternalId = it }
        )

        // 5. Direct UVC guidance if CameraX cannot use the connected webcam
        val externalBlocked = (usbDiagnostics.hasVideoClassDevice || hardwareSnapshot.externalCamera2Ids.isNotEmpty()) &&
            hardwareSnapshot.externalCameraXIds.isEmpty()
        if (externalBlocked && selectedSource != CameraSourceType.DIRECT_UVC) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
                color = colors.surfaceElevated,
                border = BorderStroke(VisionEyeTokens.BorderWidthStandard, colors.primaryAction)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(VisionEyeTokens.CardPaddingHorizontal),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "CameraX external support unavailable",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.primaryAction,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = if (uvcState.isSupportedInBuild) {
                            "This webcam is visible over USB host but not exposed through CameraX on this phone. Select USB webcam (Direct UVC) below to test direct UVC video streaming."
                        } else {
                            "This webcam is visible over USB host but not exposed through CameraX on this phone. Direct UVC diagnostics are enabled in debug builds only."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.primaryText
                    )
                }
            }
        }

        // 6. Camera Source & Use-Case / UVC Resolution Selection
        SourceSelectionSection(
            selectedSource = selectedSource,
            hardwareSnapshot = hardwareSnapshot,
            selectedProfile = selectedProfile,
            selectedUvcResolution = selectedUvcResolution,
            uvcState = uvcState,
            onSelectSource = { newSource ->
                selectedSource = newSource
                if (newSource == CameraSourceType.EXTERNAL_USB && selectedExternalId == null) {
                    selectedExternalId = hardwareSnapshot.externalCameraXIds.firstOrNull()
                }
                enableObjectDetection = false
                cameraController.setDiagnosticObjectDetectionEnabled(false)
                if (newSource == CameraSourceType.DIRECT_UVC) {
                    previewViewRef = null
                    if (cameraState is CameraState.Streaming || cameraState is CameraState.Initializing) {
                        cameraController.stopDiagnosticPreview()
                    }
                    cameraController.refreshDiagnosticUvcDevices()
                } else {
                    cameraController.stopDiagnosticUvcPreview()
                    if (cameraState is CameraState.Streaming || cameraState is CameraState.Initializing) {
                        cameraController.stopDiagnosticPreview()
                    }
                }
            },
            onSelectProfile = { newProfile ->
                selectedProfile = newProfile
                if (newProfile == CameraUseCaseProfile.PREVIEW_ONLY) {
                    enableObjectDetection = false
                    cameraController.setDiagnosticObjectDetectionEnabled(false)
                }
            },
            onSelectUvcResolution = { newRes ->
                selectedUvcResolution = newRes
                if (selectedSource == CameraSourceType.DIRECT_UVC &&
                    uvcState.sessionState.isConnectingOrActive
                ) {
                    cameraController.selectDiagnosticUvcResolution(newRes)
                }
            }
        )

        // 7. Camera Controls & Permission Prompt
        if (!hasCameraPermission) {
            VisionErrorState(
                title = "Camera permission required",
                message = "Grant Android CAMERA permission to bind and inspect USB or phone camera sources.",
                retryLabel = "Allow camera access",
                onRetry = { permissionLauncher.launch(Manifest.permission.CAMERA) }
            )
        } else {
            val startSubtitle = if (selectedSource == CameraSourceType.DIRECT_UVC) {
                "${selectedSource.displayName} • ${selectedUvcResolution.displayLabel}"
            } else {
                "${selectedSource.displayName} • ${selectedProfile.displayName}"
            }
            VisionPrimaryButton(
                text = "Start preview",
                subtitle = startSubtitle,
                iconType = VisionIconType.OBSTACLE_DETECTION,
                onClick = { startSelectedPreview() }
            )

            if (selectedSource == CameraSourceType.DIRECT_UVC &&
                uvcState.activeDevice != null &&
                !uvcState.hasUsbPermission
            ) {
                VisionSecondaryButton(
                    text = "Request UVC USB permission",
                    subtitle = uvcState.connectedProductName ?: uvcState.connectedDeviceName ?: "Tap when webcam is attached via OTG",
                    iconType = VisionIconType.RETRY,
                    onClick = { cameraController.requestDiagnosticUsbPermission() }
                )
            }

            if (selectedSource == CameraSourceType.DIRECT_UVC &&
                (uvcState.sessionState == UvcSessionState.DISCONNECTED || uvcState.sessionState == UvcSessionState.ERROR)
            ) {
                VisionSecondaryButton(
                    text = "Retry UVC connection",
                    subtitle = "Re-check USB device, permission, and open UVC stream",
                    iconType = VisionIconType.RETRY,
                    onClick = { cameraController.retryDiagnosticUvcConnection() }
                )
            }

            VisionSecondaryButton(
                text = "Stop camera",
                iconType = VisionIconType.BACK,
                onClick = {
                    enableObjectDetection = false
                    cameraController.setDiagnosticObjectDetectionEnabled(false)
                    cameraController.stopDiagnosticPreview()
                    cameraController.stopDiagnosticUvcPreview()
                }
            )
        }

        // 8. Live Preview + Optional Detection Overlay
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
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Live preview",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText,
                    modifier = Modifier.semantics { heading() }
                )

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.background)
                ) {
                    if (selectedSource == CameraSourceType.DIRECT_UVC) {
                        val uvcStreamW = uvcState.frameMetadata.width.takeIf { it > 0 }
                            ?: uvcState.negotiatedResolution?.width?.takeIf { it > 0 }
                            ?: uvcState.requestedResolution.width
                        val uvcStreamH = uvcState.frameMetadata.height.takeIf { it > 0 }
                            ?: uvcState.negotiatedResolution?.height?.takeIf { it > 0 }
                            ?: uvcState.requestedResolution.height
                        val streamAspect = uvcStreamW.toFloat() / uvcStreamH.toFloat()
                        val boxAspect = if (maxHeight > 0.dp) maxWidth / maxHeight else streamAspect
                        val (fittedW, fittedH) = if (boxAspect > streamAspect) {
                            (maxHeight * streamAspect) to maxHeight
                        } else {
                            maxWidth to (maxWidth / streamAspect)
                        }

                        var diagnosticUvcViewRef by remember { mutableStateOf<android.view.View?>(null) }
                        DisposableEffect(Unit) {
                            onDispose {
                                diagnosticUvcViewRef?.let { view ->
                                    cameraController.detachDirectUvcPreviewView(view)
                                }
                                diagnosticUvcViewRef = null
                            }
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
                                        diagnosticUvcViewRef = it
                                    }
                                }
                            )
                        }

                        val overlayHealthy = perceptionHealth.state != PerceptionHealthState.UNAVAILABLE &&
                            perceptionHealth.state != PerceptionHealthState.ERROR &&
                            perceptionHealth.state != PerceptionHealthState.STALE &&
                            perceptionHealth.state != PerceptionHealthState.INACTIVE
                        if (enableObjectDetection &&
                            uvcState.sessionState.isLiveVideoActive &&
                            yoloState.isReady &&
                            yoloState.detections.isNotEmpty() &&
                            overlayHealthy
                        ) {
                            DetectionOverlay(
                                detections = yoloState.detections,
                                streamWidth = uvcStreamW,
                                streamHeight = uvcStreamH,
                                selectedAlerts = yoloState.selectedAlerts,
                                scaleMode = PreviewScaleMode.FIT_CENTER,
                                preserveSourceAspect = true,
                                isMirrored = false
                            )
                        }

                        if (!uvcState.sessionState.isLiveVideoActive) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(colors.surfaceElevated)
                                    .padding(16.dp)
                                    .semantics(mergeDescendants = true) {},
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = when (uvcState.sessionState) {
                                            UvcSessionState.DISCONNECTED -> "USB webcam disconnected"
                                            UvcSessionState.PERMISSION_REQUIRED -> "USB permission required"
                                            UvcSessionState.WAITING_USB_PERMISSION -> "Waiting for USB permission"
                                            UvcSessionState.CONNECTING -> "Opening UVC stream..."
                                            UvcSessionState.WAITING_FOR_FIRST_FRAME -> "Waiting for first valid frame..."
                                            UvcSessionState.ERROR -> uvcState.statusMessage
                                            UvcSessionState.DEVICE_DETECTED -> "UVC webcam ready — press Start preview"
                                            UvcSessionState.IDLE -> "Direct UVC preview stopped"
                                            UvcSessionState.UNSUPPORTED_IN_BUILD -> "Debug build required for Direct UVC"
                                            UvcSessionState.STREAMING -> "Streaming"
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = if (uvcState.sessionState == UvcSessionState.DISCONNECTED ||
                                            uvcState.sessionState == UvcSessionState.ERROR
                                        ) {
                                            colors.emergencyAccent
                                        } else {
                                            colors.primaryText
                                        },
                                        textAlign = TextAlign.Center
                                    )
                                    Text(
                                        text = "No live video frames active; previous frame buffer cleared.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.supportingText,
                                        textAlign = TextAlign.Center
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
                                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                    previewViewRef = this
                                }
                            },
                            update = { view ->
                                previewViewRef = view
                            }
                        )

                        val overlayHealthy = perceptionHealth.state != PerceptionHealthState.UNAVAILABLE &&
                            perceptionHealth.state != PerceptionHealthState.ERROR &&
                            perceptionHealth.state != PerceptionHealthState.STALE &&
                            perceptionHealth.state != PerceptionHealthState.INACTIVE
                        if (enableObjectDetection &&
                            !activeSession.awaitingFreshFrameForDetection &&
                            yoloState.isReady &&
                            yoloState.detections.isNotEmpty() &&
                            overlayHealthy
                        ) {
                            DetectionOverlay(
                                detections = yoloState.detections,
                                streamWidth = frameDiagnostics.imageWidth,
                                streamHeight = frameDiagnostics.imageHeight,
                                selectedAlerts = yoloState.selectedAlerts
                            )
                        }
                    }
                }

                // Test object detection toggle (enabled for CameraX non-Preview-Only OR active Direct UVC streaming)
                val canTestDetection = if (selectedSource == CameraSourceType.DIRECT_UVC) {
                    uvcState.isSupportedInBuild && uvcState.sessionState.isLiveVideoActive
                } else {
                    selectedProfile != CameraUseCaseProfile.PREVIEW_ONLY
                }
                VisionSecondaryButton(
                    text = if (enableObjectDetection) "Test object detection: On" else "Test object detection: Off",
                    subtitle = when {
                        selectedSource == CameraSourceType.DIRECT_UVC && !uvcState.isSupportedInBuild ->
                            "Direct UVC is enabled in debug builds only"
                        selectedSource == CameraSourceType.DIRECT_UVC && !uvcState.sessionState.isLiveVideoActive ->
                            "Start Direct UVC preview and receive valid frames to test YOLO"
                        selectedSource == CameraSourceType.DIRECT_UVC && enableObjectDetection ->
                            "Shared YOLO running (~5 FPS bounded) on live UVC frames (${uvcInferenceMetrics.completedInferenceCount} inferred)"
                        selectedSource == CameraSourceType.DIRECT_UVC ->
                            "Reuses existing YOLO detector and speech controller on Direct UVC frames"
                        !canTestDetection -> "Unavailable in Preview only profile"
                        enableObjectDetection && activeSession.awaitingFreshFrameForDetection ->
                            "Waiting for fresh analysis frames before starting alerts"
                        enableObjectDetection ->
                            "YOLO running (~5 FPS throttled) on active analysis stream"
                        else -> "Reuses existing YOLO detector and speech controller"
                    },
                    enabled = canTestDetection,
                    onClick = {
                        val next = !enableObjectDetection
                        enableObjectDetection = next
                        cameraController.setDiagnosticObjectDetectionEnabled(next)
                    }
                )
            }
        }

        // 9. Active Error Banner if binding failed or webcam disconnected
        val uvcHasError = selectedSource == CameraSourceType.DIRECT_UVC &&
            (uvcState.sessionState == UvcSessionState.ERROR || uvcState.sessionState == UvcSessionState.DISCONNECTED)
        if (uvcHasError) {
            VisionErrorState(
                title = if (uvcState.sessionState == UvcSessionState.DISCONNECTED) {
                    "USB webcam disconnected"
                } else {
                    "Direct UVC error"
                },
                message = uvcState.lastError ?: uvcState.statusMessage,
                retryLabel = "Retry UVC connection",
                onRetry = { cameraController.retryDiagnosticUvcConnection() }
            )
        } else if (cameraState is CameraState.Error || activeSession.isDisconnected) {
            val errMsg = (cameraState as? CameraState.Error)?.message
                ?: activeSession.lastError
                ?: "Camera error occurred"
            VisionErrorState(
                title = if (activeSession.isDisconnected) "Webcam disconnected" else "Camera binding error",
                message = errMsg,
                retryLabel = "Retry preview",
                onRetry = { startSelectedPreview() }
            )
        }

        // 10. Real Diagnostic Metrics
        DiagnosticMetricsSection(
            selectedSource = selectedSource,
            cameraState = cameraState,
            sessionInfo = activeSession,
            frameDiagnostics = frameDiagnostics,
            uvcState = uvcState,
            uvcInferenceMetrics = uvcInferenceMetrics,
            perceptionHealth = perceptionHealth,
            yoloAnalysisGeneration = yoloState.analysisGeneration,
            yoloDetectionsCount = yoloState.detections.size,
            detectorStatus = yoloState.statusMessage,
            detectorDiagnosticDetails = yoloState.diagnosticDetails,
            objectDetectionEnabled = enableObjectDetection
        )

        // 11. Copy Diagnostic Report
        VisionSecondaryButton(
            text = if (reportCopied) "Diagnostic report copied" else "Copy diagnostic report",
            iconType = if (reportCopied) VisionIconType.CHECK else VisionIconType.READ_TEXT,
            onClick = {
                val report = buildString {
                    append(cameraController.buildDiagnosticReport())
                    appendLine("  yoloEnabled=$enableObjectDetection status=${yoloState.statusMessage} detections=${yoloState.detections.size}")
                }
                clipboardManager.setText(AnnotatedString(report))
                reportCopied = true
            }
        )

        // 12. Developer-Only M1.3A / M1.3B Performance Benchmark Panel
        PerformanceBenchmarkSection(
            benchmarkState = benchmarkState,
            benchmarkReportCopied = benchmarkReportCopied,
            onToggleThread = { cameraController.toggleBenchmarkThreadOption(it) },
            onSelectLiveThread = { cameraController.setBenchmarkLiveThreadCount(it) },
            onSelectLiveRepeats = { cameraController.setBenchmarkLiveComparisonRepeats(it) },
            onSelectSchedulerMode = { cameraController.setBenchmarkSchedulerMode(it) },
            onSelectSustainedDuration = { cameraController.setBenchmarkSustainedDurationSeconds(it) },
            onStartControlled = {
                benchmarkReportCopied = false
                cameraController.startControlledBenchmark()
            },
            onStartAbTensor = {
                benchmarkReportCopied = false
                cameraController.startAbTensorBenchmark()
            },
            onStartSameFrameAb = {
                benchmarkReportCopied = false
                cameraController.startSameFrameCameraAbComparison()
            },
            onStartLive = {
                benchmarkReportCopied = false
                cameraController.startLiveCameraBenchmark()
            },
            onStartLiveThreadCompare = {
                benchmarkReportCopied = false
                cameraController.startLiveThreadComparisonBenchmark()
            },
            onStartSustained = {
                benchmarkReportCopied = false
                cameraController.startSustainedThermalBenchmark()
            },
            onSelectBackendRepeats = { cameraController.setBackendComparisonRepeats(it) },
            onCheckGpuCompatibility = {
                benchmarkReportCopied = false
                cameraController.checkGpuCompatibility()
            },
            onStartControlledBackend = {
                benchmarkReportCopied = false
                cameraController.startControlledBackendComparison()
            },
            onStartSameFrameBackend = {
                benchmarkReportCopied = false
                cameraController.startSameFrameBackendVerification()
            },
            onStartLiveBackend = {
                benchmarkReportCopied = false
                cameraController.startLiveBackendComparison()
            },
            onStartSustainedGpu = {
                benchmarkReportCopied = false
                cameraController.startSustainedGpuBenchmark()
            },
            onCancel = { cameraController.cancelBenchmark() },
            onCopyReport = {
                clipboardManager.setText(AnnotatedString(cameraController.buildBenchmarkReport()))
                benchmarkReportCopied = true
            }
        )
    }
}

@Composable
private fun PerformanceBenchmarkSection(
    benchmarkState: BenchmarkUiState,
    benchmarkReportCopied: Boolean,
    onToggleThread: (Int) -> Unit,
    onSelectLiveThread: (Int) -> Unit,
    onSelectLiveRepeats: (Int) -> Unit,
    onSelectSchedulerMode: (SchedulerBenchmarkMode) -> Unit,
    onSelectSustainedDuration: (Int) -> Unit,
    onStartControlled: () -> Unit,
    onStartAbTensor: () -> Unit,
    onStartSameFrameAb: () -> Unit,
    onStartLive: () -> Unit,
    onStartLiveThreadCompare: () -> Unit,
    onStartSustained: () -> Unit,
    onSelectBackendRepeats: (Int) -> Unit,
    onCheckGpuCompatibility: () -> Unit,
    onStartControlledBackend: () -> Unit,
    onStartSameFrameBackend: () -> Unit,
    onStartLiveBackend: () -> Unit,
    onStartSustainedGpu: () -> Unit,
    onCancel: () -> Unit,
    onCopyReport: () -> Unit
) {
    val colors = VisionEyeTheme.colors
    val meta = benchmarkState.detectorMetadata
    val thermal = benchmarkState.latestThermalSnapshot
    val isRunning = benchmarkState.isRunning

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Performance benchmarks (developer)",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText,
                modifier = Modifier.semantics { heading() }
            )

            MetricLine(
                "Model",
                meta?.let {
                    val sizeKb = it.modelAssetSizeBytes?.let { b -> "${b / 1024} KB" } ?: "N/A"
                    "YOLOv8n · ${it.modelInputLayout} ${it.modelInputShape} ${it.inputDataType} · $sizeKb"
                } ?: "Initializing",
                forceVertical = true
            )
            MetricLine(
                "Runtime & threads",
                meta?.let {
                    "${it.activeThreadCount} active threads (${it.availableProcessors} cores)"
                } ?: "N/A",
                forceVertical = true
            )
            MetricLine(
                "Execution backend",
                meta?.runtimeExecutionNote ?: "TFLite CPU interpreter",
                forceVertical = true
            )
            val bStatus = benchmarkState.backendStatus
            MetricLine(
                "Requested / active backend",
                "requested=${bStatus.requestedBackend.name} · active=${bStatus.activeBackend.name} · state=${bStatus.initState.name}",
                forceVertical = true
            )
            bStatus.compatibilityResult?.let { compat ->
                MetricLine(
                    "GPU compatibility",
                    "supported=${compat.isSupported} (${compat.checkedOnThread}) · ${compat.details}",
                    forceVertical = true
                )
            }
            if (bStatus.failureReason != null) {
                MetricLine(
                    "GPU backend status note",
                    "[${bStatus.failureCategory.name}] ${bStatus.failureReason}",
                    forceVertical = true
                )
            }
            MetricLine(
                "Device & thermal",
                if (thermal != null) {
                    val tempStr = thermal.batteryTempCelsius?.let { String.format(Locale.US, "%.1f C", it) } ?: "N/A"
                    val batStr = thermal.batteryLevelPercent?.let { "$it%" } ?: "N/A"
                    "Thermal=${thermal.thermalStatusLabel} · Battery=$batStr (${thermal.batteryStatusLabel}, Battery temp=$tempStr)"
                } else {
                    "Unavailable"
                },
                forceVertical = true
            )
            MetricLine(
                "Benchmark state",
                "${benchmarkState.lifecycleState.name}: ${benchmarkState.statusMessage}",
                forceVertical = true
            )

            if (isRunning) {
                LinearProgressIndicator(
                    progress = { benchmarkState.progressFraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = colors.primaryAction,
                    trackColor = colors.background
                )
                Text(
                    text = benchmarkState.progressLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primaryAction
                )
                VisionSecondaryButton(
                    text = "Cancel active benchmark",
                    iconType = VisionIconType.ERROR,
                    onClick = onCancel
                )
            } else {
                Text(
                    text = "Controlled benchmark candidate CPU threads",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    benchmarkState.availableThreadOptions.forEach { count ->
                        val selected = count in benchmarkState.selectedCandidateThreads
                        Surface(
                            onClick = { onToggleThread(count) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) colors.primaryAction else colors.background,
                            border = BorderStroke(1.dp, if (selected) colors.primaryAction else colors.border),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .semantics {
                                    role = Role.Checkbox
                                    stateDescription = if (selected) "Selected" else "Not selected"
                                    contentDescription = "$count CPU threads"
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 8.dp)) {
                                Text(
                                    text = "${count}T",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) colors.onPrimaryAction else colors.primaryText
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Live / sustained scheduler mode",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SchedulerBenchmarkMode.entries.forEach { mode ->
                        val isSelected = benchmarkState.schedulerMode == mode
                        SourceOptionButton(
                            label = mode.displayName,
                            selected = isSelected,
                            enabled = true,
                            onClick = { onSelectSchedulerMode(mode) }
                        )
                    }
                }

                Text(
                    text = "Sustained run duration",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(60 to "1 min quick", 300 to "5 min standard").forEach { (sec, label) ->
                        val isSelected = benchmarkState.sustainedDurationSeconds == sec
                        Surface(
                            onClick = { onSelectSustainedDuration(sec) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) colors.primaryAction else colors.background,
                            border = BorderStroke(1.dp, if (isSelected) colors.primaryAction else colors.border),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .semantics {
                                    role = Role.RadioButton
                                    stateDescription = if (isSelected) "Selected" else "Not selected"
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(8.dp)) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isSelected) colors.onPrimaryAction else colors.primaryText
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Live single-run CPU threads (2T vs 4T)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(2, 4).forEach { count ->
                        val isSelected = benchmarkState.selectedLiveThreadCount == count
                        Surface(
                            onClick = { onSelectLiveThread(count) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) colors.primaryAction else colors.background,
                            border = BorderStroke(1.dp, if (isSelected) colors.primaryAction else colors.border),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .semantics {
                                    role = Role.RadioButton
                                    stateDescription = if (isSelected) "Selected" else "Not selected"
                                    contentDescription = "$count live CPU threads"
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(8.dp)) {
                                Text(
                                    text = "${count}T live",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isSelected) colors.onPrimaryAction else colors.primaryText
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Paired 2T vs 4T live repeats (alternating order)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(1 to "1x (4T→2T)", 2 to "2x (4→2→2→4)").forEach { (rep, label) ->
                        val isSelected = benchmarkState.liveComparisonRepeats == rep
                        Surface(
                            onClick = { onSelectLiveRepeats(rep) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) colors.primaryAction else colors.background,
                            border = BorderStroke(1.dp, if (isSelected) colors.primaryAction else colors.border),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .semantics {
                                    role = Role.RadioButton
                                    stateDescription = if (isSelected) "Selected" else "Not selected"
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(8.dp)) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isSelected) colors.onPrimaryAction else colors.primaryText
                                )
                            }
                        }
                    }
                }

                VisionPrimaryButton(
                    text = "Run A/B tensor benchmark (10w / 50m)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    onClick = onStartAbTensor
                )
                VisionSecondaryButton(
                    text = "Verify A/B on 1 live camera frame",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    onClick = onStartSameFrameAb
                )
                VisionSecondaryButton(
                    text = "Run controlled thread sweep (10w / 50m)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    onClick = onStartControlled
                )
                VisionSecondaryButton(
                    text = "Run live phone benchmark (${benchmarkState.selectedLiveThreadCount}T · 10s / 60s)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    onClick = onStartLive
                )
                VisionSecondaryButton(
                    text = "Run paired 2T vs 4T live comparison (${benchmarkState.liveComparisonRepeats}x · 10s / 30s)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    onClick = onStartLiveThreadCompare
                )
                VisionSecondaryButton(
                    text = "Run sustained thermal (${benchmarkState.sustainedDurationSeconds}s)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    onClick = onStartSustained
                )

                Text(
                    text = "Experimental GPU backend evaluation (developer only)",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryAction,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Text(
                    text = "CPU 4T remains production default. GPU controls isolate delegate execution on a dedicated thread and restore CPU afterward.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.supportingText
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(1 to "1x (CPU→GPU)", 2 to "2x (CPU→GPU→GPU→CPU)").forEach { (rep, label) ->
                        val isSelected = benchmarkState.backendComparisonRepeats == rep
                        Surface(
                            onClick = { onSelectBackendRepeats(rep) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) colors.primaryAction else colors.background,
                            border = BorderStroke(1.dp, if (isSelected) colors.primaryAction else colors.border),
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .semantics {
                                    role = Role.RadioButton
                                    stateDescription = if (isSelected) "Selected" else "Not selected"
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(8.dp)) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isSelected) colors.onPrimaryAction else colors.primaryText
                                )
                            }
                        }
                    }
                }
                VisionSecondaryButton(
                    text = "Check GPU compatibility",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    enabled = !isRunning,
                    onClick = onCheckGpuCompatibility
                )
                VisionSecondaryButton(
                    text = "Run CPU vs GPU controlled (${benchmarkState.backendComparisonRepeats}x · 10w / 50m)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    enabled = !isRunning,
                    onClick = onStartControlledBackend
                )
                VisionSecondaryButton(
                    text = "Verify CPU vs GPU on 1 camera frame",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    enabled = !isRunning,
                    onClick = onStartSameFrameBackend
                )
                VisionSecondaryButton(
                    text = "Run live CPU vs GPU comparison (${benchmarkState.backendComparisonRepeats}x · 10s / 60s)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    enabled = !isRunning,
                    onClick = onStartLiveBackend
                )
                VisionSecondaryButton(
                    text = "Run sustained GPU benchmark (${benchmarkState.sustainedDurationSeconds}s)",
                    iconType = VisionIconType.OBSTACLE_DETECTION,
                    enabled = !isRunning,
                    onClick = onStartSustainedGpu
                )
            }

            if (benchmarkState.errorMessage != null) {
                Text(
                    text = benchmarkState.errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.emergencyAccent
                )
            }

            if (benchmarkState.controlledResults.isNotEmpty()) {
                Text(
                    text = "Controlled synthetic results (latency/stability only)",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                benchmarkState.controlledResults.forEach { res ->
                    val tot = res.stageLatencies.detectorTotal
                    val interp = res.stageLatencies.interpreter
                    val cons = res.consistencyAgainstBaseline
                    val consText = if (cons != null) {
                        "overlap=${String.format(Locale.US, "%.0f%%", cons.classOverlapRatio * 100)} IoU=${String.format(Locale.US, "%.2f", cons.meanMatchedIoU)}"
                    } else {
                        "baseline"
                    }
                    MetricLine(
                        label = "${res.threadCount}T (n=${tot.sampleCount}, init=${res.initializationDurationMs?.let { String.format(Locale.US, "%.1f", it) } ?: "N/A"}ms)",
                        value = "det mean=${fmtDistMs(tot)} p50=${String.format(Locale.US, "%.1f", tot.p50Ms)} p95=${String.format(Locale.US, "%.1f", tot.p95Ms)} · interp mean=${fmtDistMs(interp)} · $consText",
                        forceVertical = true
                    )
                }
            }

            benchmarkState.abBenchmarkSummary?.let { ab ->
                val refTensor = ab.referenceResult.stageLatencies.tensorPrep
                val optTensor = ab.optimizedResult.stageLatencies.tensorPrep
                val refDet = ab.referenceResult.stageLatencies.detectorTotal
                val optDet = ab.optimizedResult.stageLatencies.detectorTotal
                Text(
                    text = "A/B tensor prep (${ab.threadCount}T, ${ab.frameWidth}x${ab.frameHeight})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                MetricLine(
                    "Original scalar tensorPrep / total",
                    "tensor=${fmtDistMs(refTensor)} (p50=${String.format(Locale.US, "%.1f", refTensor.p50Ms)} p95=${String.format(Locale.US, "%.1f", refTensor.p95Ms)}) · det=${fmtDistMs(refDet)}",
                    forceVertical = true
                )
                MetricLine(
                    "Optimized bulk tensorPrep / total",
                    "tensor=${fmtDistMs(optTensor)} (p50=${String.format(Locale.US, "%.1f", optTensor.p50Ms)} p95=${String.format(Locale.US, "%.1f", optTensor.p95Ms)}) · det=${fmtDistMs(optDet)}",
                    forceVertical = true
                )
                ab.tensorEquivalence?.let { eq ->
                    MetricLine(
                        "Raw tensor & scratch",
                        "bitwiseEqual=${eq.isBitwiseEqual} (maxDiff=${eq.maxAbsDiff}) · scratch=${String.format(Locale.US, "%.2f", ab.scratchMemoryBytes / (1024.0 * 1024.0))} MiB",
                        forceVertical = true
                    )
                }
                ab.outputConsistency?.let { cons ->
                    MetricLine("Output check", cons.evidenceNote, forceVertical = true)
                }
            }

            benchmarkState.sameFrameAbResult?.let { sf ->
                Text(
                    text = "Same-frame live A/B verification (${sf.frameWidth}x${sf.frameHeight})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                MetricLine(
                    "Tensor & detections",
                    "bitwiseEqual=${sf.tensorEquivalence?.isBitwiseEqual} · ref=${sf.outputConsistency.baselineCount} ${sf.outputConsistency.baselineClassIds} vs opt=${sf.outputConsistency.candidateCount} ${sf.outputConsistency.candidateClassIds} · IoU=${String.format(Locale.US, "%.2f", sf.outputConsistency.meanMatchedIoU)}",
                    forceVertical = true
                )
                MetricLine("Note", sf.verificationNote, forceVertical = true)
            }

            benchmarkState.liveSummary?.let { live ->
                Text(
                    text = "Live camera benchmark summary (${live.schedulerTargetFpsConfigured.let { if (it > 0) "$it FPS" else "Unthrottled" }})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                MetricLine("Regime", live.bottleneckClassification, forceVertical = true)
                MetricLine(
                    "Throughput (physical cam FPS unavailable)",
                    "analyzerDelivered=${String.format(Locale.US, "%.1f", live.receivedFps)} FPS · admitted=${String.format(Locale.US, "%.1f", live.admittedFps)} FPS · completed=${String.format(Locale.US, "%.1f", live.completedFps)} FPS (appSkipped=${live.droppedFrames}, fails=${live.failedFrames})",
                    forceVertical = true
                )
                MetricLine(
                    "Stage means / rolling p95 (ms)",
                    "conv=${fmtMeanP95(live.stageLatencies.conversion)} | rot=${fmtMeanP95(live.stageLatencies.rotationPreprocess)} | tensor=${fmtMeanP95(live.stageLatencies.tensorPrep)} | interp=${fmtMeanP95(live.stageLatencies.interpreter)} | decode=${fmtMeanP95(live.stageLatencies.decode)} | nms=${fmtMeanP95(live.stageLatencies.nms)} | dec=${fmtMeanP95(live.stageLatencies.decisionEngine)} | total=${fmtMeanP95(live.stageLatencies.totalFrameProcessing)}",
                    forceVertical = true
                )
                MetricLine(
                    "Host arrival freshness mean / p95 (ms)",
                    "arrival->start=${fmtMeanP95(live.freshnessLatencies.arrivalToAdmissionMs)} | start->done=${fmtMeanP95(live.freshnessLatencies.analysisStartToCompletionMs)} | arrival->pub=${fmtMeanP95(live.freshnessLatencies.arrivalToPublicationMs)}",
                    forceVertical = true
                )
            }

            benchmarkState.liveThreadComparison?.let { cmp ->
                Text(
                    text = "Live 2T vs 4T comparison (${cmp.executionOrder.joinToString("→")})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                MetricLine(
                    "Paired summary",
                    "2T meanDet=${String.format(Locale.US, "%.1f", cmp.twoThreadDetectorMeanMs)}ms (${String.format(Locale.US, "%.1f", cmp.twoThreadCompletedFps)} FPS) vs 4T meanDet=${String.format(Locale.US, "%.1f", cmp.fourThreadDetectorMeanMs)}ms (${String.format(Locale.US, "%.1f", cmp.fourThreadCompletedFps)} FPS)",
                    forceVertical = true
                )
            }

            val early = benchmarkState.sustainedEarlyWindow
            val late = benchmarkState.sustainedLateWindow
            if (early != null && late != null) {
                Text(
                    text = "Sustained thermal drift comparison",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                MetricLine(
                    early.windowLabel,
                    "FPS=${String.format(Locale.US, "%.1f", early.completedFps)} · det=${fmtMeanP95(early.detectorTotal)} · interp=${fmtMeanP95(early.interpreter)} · thermal=${early.thermalSnapshot?.thermalStatusLabel ?: "N/A"}",
                    forceVertical = true
                )
                MetricLine(
                    late.windowLabel,
                    "FPS=${String.format(Locale.US, "%.1f", late.completedFps)} · det=${fmtMeanP95(late.detectorTotal)} · interp=${fmtMeanP95(late.interpreter)} · thermal=${late.thermalSnapshot?.thermalStatusLabel ?: "N/A"}",
                    forceVertical = true
                )
            }

            benchmarkState.controlledBackendComparison?.let { ctrl ->
                Text(
                    text = "Controlled CPU vs GPU (${ctrl.executionOrder.joinToString("→") { it.name }})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                val gpuInterpStr = ctrl.gpuInterpreterMeanMs?.let { "${String.format(Locale.US, "%.1f", it)}ms" } ?: "Unavailable"
                val gpuDetStr = ctrl.gpuDetectorMeanMs?.let { "${String.format(Locale.US, "%.1f", it)}ms" } ?: "Unavailable"
                MetricLine(
                    "Controlled means",
                    "CPU interp=${String.format(Locale.US, "%.1f", ctrl.cpuInterpreterMeanMs)}ms det=${String.format(Locale.US, "%.1f", ctrl.cpuDetectorMeanMs)}ms | GPU interp=$gpuInterpStr det=$gpuDetStr (fails=${ctrl.gpuFailedCount})",
                    forceVertical = true
                )
                MetricLine("Note", ctrl.comparisonNote, forceVertical = true)
            }

            benchmarkState.sameFrameBackendVerification?.let { sf ->
                Text(
                    text = "Same-frame CPU vs GPU (${sf.frameWidth}x${sf.frameHeight})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                val detStr = sf.detectionConsistency?.let {
                    "cpu=${it.cpuCount} ${it.cpuClassIds} vs gpu=${it.gpuCount} ${it.gpuClassIds} · meanIoU=${String.format(Locale.US, "%.2f", it.meanMatchedIoU)} · meetsCriteria=${it.meetsEquivalenceCriteria}"
                } ?: "GPU failed/unsupported (${sf.gpuFailureCategory.name})"
                MetricLine("Verification", detStr, forceVertical = true)
                sf.rawOutputComparison?.let { raw ->
                    MetricLine(
                        "Raw output diff",
                        "shapesMatch=${raw.shapesMatch} · nonFinite=${raw.cpuNonFiniteCount}/${raw.gpuNonFiniteCount} · maxDiff=${String.format(Locale.US, "%.4f", raw.maxAbsDiff)} · rmse=${String.format(Locale.US, "%.5f", raw.rmse)}",
                        forceVertical = true
                    )
                }
                MetricLine("Note", sf.verificationNote, forceVertical = true)
            }

            benchmarkState.liveBackendComparison?.let { liveCmp ->
                Text(
                    text = "Live CPU vs GPU (${liveCmp.executionOrder.joinToString("→") { it.name }})",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                val gpuStr = liveCmp.gpuDetectorMeanMs?.let {
                    "${String.format(Locale.US, "%.1f", it)}ms (${String.format(Locale.US, "%.1f", liveCmp.gpuCompletedFps ?: 0.0)} FPS)"
                } ?: "Unavailable"
                MetricLine(
                    "Live comparison summary",
                    "CPU=${String.format(Locale.US, "%.1f", liveCmp.cpuDetectorMeanMs)}ms (${String.format(Locale.US, "%.1f", liveCmp.cpuCompletedFps)} FPS) vs GPU=$gpuStr (fails=${liveCmp.gpuTotalFailedFrames})",
                    forceVertical = true
                )
                MetricLine("Note", liveCmp.comparisonNote, forceVertical = true)
            }

            benchmarkState.sustainedGpuSummary?.let { sus ->
                Text(
                    text = "Sustained experimental GPU summary",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryText
                )
                MetricLine(
                    "Thermal & failures",
                    "state=${sus.backendStatus.initState.name} · thermal=${sus.thermalProgression} · failed=${sus.totalFailedInferences}${sus.stoppedEarlyReason?.let { " · $it" } ?: ""}",
                    forceVertical = true
                )
            }

            if (benchmarkState.lastCompletedReportText != null || benchmarkState.lifecycleState != BenchmarkLifecycleState.IDLE) {
                VisionSecondaryButton(
                    text = if (benchmarkReportCopied) "Benchmark report copied" else "Copy benchmark report",
                    iconType = if (benchmarkReportCopied) VisionIconType.CHECK else VisionIconType.READ_TEXT,
                    onClick = onCopyReport
                )
            }
        }
    }
}

private fun fmtDistMs(d: LatencyDistributionSnapshot): String =
    if (d.sampleCount == 0) "N/A" else "${String.format(Locale.US, "%.1f", d.meanMs)}ms"

private fun fmtMeanP95(d: LatencyDistributionSnapshot): String =
    if (d.sampleCount == 0) "N/A" else "${String.format(Locale.US, "%.1f", d.meanMs)}/${String.format(Locale.US, "%.1f", d.p95Ms)}"

@Composable
private fun FeasibilityStatusSection(
    feasibilityState: ExternalCameraFeasibilityState,
    selectedSource: CameraSourceType,
    uvcState: UvcDiagnosticState
) {
    val (bannerText, severity) = if (selectedSource == CameraSourceType.DIRECT_UVC) {
        when (uvcState.sessionState) {
            UvcSessionState.STREAMING ->
                "Direct UVC streaming (${uvcState.frameMetadata.validFrameCount} valid frames)" to VisionStatusSeverity.SUCCESS
            UvcSessionState.WAITING_FOR_FIRST_FRAME,
            UvcSessionState.CONNECTING,
            UvcSessionState.WAITING_USB_PERMISSION,
            UvcSessionState.DEVICE_DETECTED -> uvcState.statusMessage to VisionStatusSeverity.ACTIVE
            UvcSessionState.ERROR,
            UvcSessionState.DISCONNECTED -> (uvcState.lastError ?: uvcState.statusMessage) to VisionStatusSeverity.ERROR
            UvcSessionState.PERMISSION_REQUIRED,
            UvcSessionState.UNSUPPORTED_IN_BUILD,
            UvcSessionState.IDLE -> uvcState.statusMessage to VisionStatusSeverity.WARNING
        }
    } else {
        val sev = when (feasibilityState) {
            ExternalCameraFeasibilityState.ANALYSIS_FRAMES_RECEIVED -> VisionStatusSeverity.SUCCESS
            ExternalCameraFeasibilityState.PREVIEW_WORKING,
            ExternalCameraFeasibilityState.AVAILABLE_THROUGH_CAMERAX -> VisionStatusSeverity.ACTIVE
            ExternalCameraFeasibilityState.CAMERA_BINDING_FAILED,
            ExternalCameraFeasibilityState.USB_WEBCAM_CAMERA2_UNAVAILABLE -> VisionStatusSeverity.ERROR
            else -> VisionStatusSeverity.WARNING
        }
        feasibilityState.summary to sev
    }

    VisionStatusIndicator(
        text = bannerText,
        severity = severity,
        iconType = VisionIconType.OBSTACLE_DETECTION,
        announceChanges = true
    )
}

@Composable
private fun UsbConnectionSection(
    usbSnapshot: UsbHostDiagnosticSnapshot,
    onRequestPermission: (String) -> Unit
) {
    val colors = VisionEyeTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "USB connection status",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText,
                modifier = Modifier.semantics { heading() }
            )

            Text(
                text = "USB host supported: ${if (usbSnapshot.isUsbHostSupported) "Yes" else "No"}",
                style = MaterialTheme.typography.bodyLarge,
                color = colors.primaryText
            )

            Text(
                text = "Android CAMERA permission: ${if (usbSnapshot.hasCameraPermission) "Granted" else "Not granted"}",
                style = MaterialTheme.typography.bodyMedium,
                color = if (usbSnapshot.hasCameraPermission) colors.successAccent else colors.emergencyAccent
            )

            Text(
                text = "UsbManager.deviceList size: ${usbSnapshot.rawDeviceCount} (inspected: ${usbSnapshot.inspectedDeviceCount})",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.primaryText
            )

            if (usbSnapshot.enumerationErrorCategory != null || !usbSnapshot.enumerationErrorMessage.isNullOrBlank()) {
                Text(
                    text = "USB enumeration error [${usbSnapshot.enumerationErrorCategory ?: "Error"}]: ${usbSnapshot.enumerationErrorMessage ?: "Unknown"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.emergencyAccent
                )
            }

            if (!usbSnapshot.lastEventSummary.isNullOrBlank()) {
                Text(
                    text = "Last USB event: ${usbSnapshot.lastEventSummary}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primaryAction
                )
            }

            if (usbSnapshot.devices.isEmpty()) {
                val emptyText = when {
                    !usbSnapshot.usbManagerAvailable -> "Android UsbManager system service is unavailable."
                    !usbSnapshot.hasCameraPermission ->
                        "UsbManager.deviceList reported 0 devices. Grant Android CAMERA permission above because Android may hide USB video devices without CAMERA permission."
                    usbSnapshot.enumerationErrorCategory != null ->
                        "USB enumeration failed before devices could be listed."
                    else -> "No USB devices reported in UsbManager.deviceList."
                }
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
            } else {
                usbSnapshot.devices.forEach { dev ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = colors.surfaceElevated
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = dev.productName ?: dev.deviceName,
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.primaryText,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "VID: ${dev.vendorIdHex} (${dev.vendorId}) • PID: ${dev.productIdHex} (${dev.productId})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.supportingText
                            )
                            Text(
                                text = "Device class: ${dev.deviceClassLabel}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.supportingText
                            )
                            val ifaceSummary = if (dev.interfaces.isEmpty()) {
                                "None"
                            } else {
                                dev.interfaces.joinToString(", ") { "#${it.id}: ${it.classLabel}" }
                            }
                            Text(
                                text = "Interfaces: $ifaceSummary",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.supportingText
                            )
                            Text(
                                text = "USB video class (UVC) interface: ${if (dev.hasVideoClassInterface) "Present" else "Not found"}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (dev.hasVideoClassInterface) colors.successAccent else colors.supportingText
                            )
                            Text(
                                text = "USB host permission: ${if (dev.hasPermission) "Granted" else "Not granted"}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (dev.hasPermission) colors.successAccent else colors.primaryAction
                            )
                            if (!dev.deviceInspectionError.isNullOrBlank()) {
                                Text(
                                    text = "Device inspection note: ${dev.deviceInspectionError}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.emergencyAccent
                                )
                            }
                            if (!dev.hasPermission) {
                                VisionSecondaryButton(
                                    text = "Request USB permission",
                                    minHeight = VisionEyeTokens.MinTouchTarget,
                                    onClick = { onRequestPermission(dev.deviceName) }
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
private fun CameraEnumerationSection(
    hardwareSnapshot: CameraHardwareSnapshot,
    selectedExternalId: String?,
    onSelectExternalId: (String) -> Unit
) {
    val colors = VisionEyeTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Camera2 & CameraX enumeration",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText,
                modifier = Modifier.semantics { heading() }
            )

            Text(
                text = "Camera2 cameras (${hardwareSnapshot.camera2Devices.size}):",
                style = MaterialTheme.typography.titleMedium,
                color = colors.primaryAction
            )

            hardwareSnapshot.camera2Devices.forEach { cam ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "ID ${cam.cameraId} • ${cam.lensFacingLabel} • Level: ${cam.hardwareLevelLabel}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (cam.isExternal) colors.successAccent else colors.primaryText,
                        fontWeight = if (cam.isExternal) FontWeight.Bold else FontWeight.Normal
                    )
                    Text(
                        text = "YUV sizes: ${cam.yuvOutputSizes.take(4).ifEmpty { listOf("None") }.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.supportingText
                    )
                    Text(
                        text = "FPS ranges: ${cam.fpsRanges.take(4).ifEmpty { listOf("Unreported") }.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.supportingText
                    )
                }
            }

            Text(
                text = "CameraX available cameras (${hardwareSnapshot.cameraXDevices.size}):",
                style = MaterialTheme.typography.titleMedium,
                color = colors.primaryAction
            )

            if (hardwareSnapshot.cameraXDevices.isEmpty()) {
                Text(
                    text = "Tap Refresh device information to inspect CameraX.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
            } else {
                hardwareSnapshot.cameraXDevices.forEach { cx ->
                    val id = cx.camera2Id
                    val isPicked = cx.isExternal && id != null && id == selectedExternalId
                    Text(
                        text = "ID ${id ?: "?"} • ${cx.lensFacingLabel} • ${cx.implementationType}" +
                            if (isPicked) " (Selected)" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (cx.isExternal) colors.successAccent else colors.primaryText
                    )
                    if (cx.isExternal && id != null && hardwareSnapshot.externalCameraXIds.size > 1) {
                        VisionSecondaryButton(
                            text = "Select external ID $id",
                            minHeight = VisionEyeTokens.MinTouchTarget,
                            onClick = { onSelectExternalId(id) }
                        )
                    }
                }
            }

            if (!hardwareSnapshot.inspectionError.isNullOrBlank()) {
                Text(
                    text = hardwareSnapshot.inspectionError,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.emergencyAccent
                )
            }
        }
    }
}

@Composable
private fun SourceSelectionSection(
    selectedSource: CameraSourceType,
    hardwareSnapshot: CameraHardwareSnapshot,
    selectedProfile: CameraUseCaseProfile,
    selectedUvcResolution: UvcResolution,
    uvcState: UvcDiagnosticState,
    onSelectSource: (CameraSourceType) -> Unit,
    onSelectProfile: (CameraUseCaseProfile) -> Unit,
    onSelectUvcResolution: (UvcResolution) -> Unit
) {
    val colors = VisionEyeTheme.colors
    val hasExternalCameraX = hardwareSnapshot.externalCameraXIds.isNotEmpty()

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Camera source selection",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText,
                modifier = Modifier.semantics { heading() }
            )

            SourceOptionButton(
                label = "Phone camera (Back)",
                selected = selectedSource == CameraSourceType.PHONE_BACK,
                enabled = true,
                onClick = { onSelectSource(CameraSourceType.PHONE_BACK) }
            )

            SourceOptionButton(
                label = if (hasExternalCameraX) {
                    "USB webcam (${hardwareSnapshot.externalCameraXIds.joinToString()})"
                } else {
                    "USB webcam (Unavailable in CameraX)"
                },
                selected = selectedSource == CameraSourceType.EXTERNAL_USB,
                enabled = hasExternalCameraX,
                onClick = { onSelectSource(CameraSourceType.EXTERNAL_USB) }
            )

            val uvcLabel = when {
                !uvcState.isSupportedInBuild -> "USB webcam (Direct UVC • Debug build only)"
                uvcState.connectedDeviceName != null ->
                    "USB webcam (Direct UVC • ${uvcState.connectedProductName ?: uvcState.vendorIdHex ?: "Detected"})"
                else -> "USB webcam (Direct UVC)"
            }
            SourceOptionButton(
                label = uvcLabel,
                selected = selectedSource == CameraSourceType.DIRECT_UVC,
                enabled = uvcState.isSupportedInBuild,
                onClick = { onSelectSource(CameraSourceType.DIRECT_UVC) }
            )

            if (selectedSource == CameraSourceType.DIRECT_UVC) {
                val resolutionOptions = UvcCapabilityResolver.selectableResolutions(uvcState)
                val capabilitiesKnown = uvcState.supportedResolutions.isNotEmpty()
                Text(
                    text = if (capabilitiesKnown) {
                        "Supported UVC resolutions (${resolutionOptions.size})"
                    } else {
                        "Initial UVC resolution (device capabilities queried on open)"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryAction
                )

                resolutionOptions.forEach { res ->
                    SourceOptionButton(
                        label = res.displayLabel,
                        selected = selectedUvcResolution.width == res.width && selectedUvcResolution.height == res.height,
                        enabled = uvcState.isSupportedInBuild,
                        onClick = { onSelectUvcResolution(res) }
                    )
                }
            } else {
                Text(
                    text = "Use-case binding profile",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryAction
                )

                CameraUseCaseProfile.entries.forEach { profile ->
                    SourceOptionButton(
                        label = profile.displayName,
                        selected = selectedProfile == profile,
                        enabled = true,
                        onClick = { onSelectProfile(profile) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceOptionButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = VisionEyeTheme.colors
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = VisionEyeTokens.MinTouchTarget)
            .semantics(mergeDescendants = true) {
                role = Role.RadioButton
                stateDescription = if (selected) "Selected" else "Not selected"
                contentDescription = label
            },
        shape = RoundedCornerShape(10.dp),
        color = if (selected) colors.surfaceElevated else colors.background,
        border = BorderStroke(
            if (selected) VisionEyeTokens.BorderWidthEmphasis else VisionEyeTokens.BorderWidthStandard,
            if (selected) colors.primaryAction else colors.border
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) colors.primaryText else colors.supportingText,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.weight(1f)
            )
            if (selected) {
                Text(
                    text = "Selected",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primaryAction
                )
            }
        }
    }
}

@Composable
private fun DiagnosticMetricsSection(
    selectedSource: CameraSourceType,
    cameraState: CameraState,
    sessionInfo: ActiveCameraSessionInfo,
    frameDiagnostics: FrameAnalysisDiagnostics,
    uvcState: UvcDiagnosticState,
    uvcInferenceMetrics: BoundedPipelineMetrics,
    perceptionHealth: PerceptionHealthSnapshot,
    yoloAnalysisGeneration: Long,
    yoloDetectionsCount: Int,
    detectorStatus: String,
    detectorDiagnosticDetails: String?,
    objectDetectionEnabled: Boolean
) {
    val colors = VisionEyeTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(VisionEyeTokens.CardCornerRadius),
        color = colors.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(VisionEyeTokens.CardPaddingHorizontal),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Diagnostic metrics",
                style = MaterialTheme.typography.titleLarge,
                color = colors.primaryText,
                modifier = Modifier.semantics { heading() }
            )

            MetricLine(
                "Perception health",
                "${perceptionHealth.state.label}: ${perceptionHealth.reason}",
                forceVertical = true
            )
            MetricLine("Analysis generation", yoloAnalysisGeneration.toString())

            if (selectedSource == CameraSourceType.DIRECT_UVC) {
                val frame = uvcState.frameMetadata
                val isLive = uvcState.sessionState.isLiveVideoActive
                val supportedSizesText = if (uvcState.supportedResolutions.isEmpty()) {
                    "Not yet discovered"
                } else {
                    uvcState.supportedResolutions.joinToString(", ") { it.sizeKey }
                }
                MetricLine("Active source", selectedSource.displayName)
                MetricLine("Active session ID", uvcState.sessionGeneration.toString())
                MetricLine("Direct UVC state", uvcState.sessionState.label)
                MetricLine(
                    "UVC device",
                    uvcState.connectedProductName ?: uvcState.connectedDeviceName ?: "None",
                    forceVertical = true
                )
                MetricLine(
                    "UVC VID / PID",
                    if (uvcState.vendorIdHex != null && uvcState.productIdHex != null) {
                        "${uvcState.vendorIdHex} / ${uvcState.productIdHex}"
                    } else {
                        "N/A"
                    }
                )
                MetricLine("UVC USB permission", if (uvcState.hasUsbPermission) "Granted" else "Not granted")
                MetricLine("Requested resolution", uvcState.requestedResolutionLabel)
                MetricLine("Negotiated resolution", uvcState.negotiatedResolutionLabel)
                MetricLine(
                    "Supported UVC sizes",
                    supportedSizesText,
                    forceVertical = true
                )
                MetricLine("Requested transport", uvcState.requestedTransportFormat)
                MetricLine(
                    "Negotiated transport",
                    uvcState.negotiatedTransportFormat,
                    forceVertical = true
                )
                MetricLine("Decoded pixel format", frame.decodedPixelFormat)
                MetricLine("Valid frames", frame.validFrameCount.toString())
                MetricLine("Invalid frames", frame.invalidFrameCount.toString())
                MetricLine(
                    "Received valid FPS",
                    if (isLive) {
                        "${String.format(Locale.US, "%.1f", frame.receivedFps)} FPS"
                    } else {
                        "0.0 FPS"
                    }
                )
                MetricLine(
                    "Object detection state",
                    if (objectDetectionEnabled && isLive) "On ($detectorStatus)" else "Off ($detectorStatus)"
                )
                MetricLine(
                    "Current detections",
                    if (objectDetectionEnabled && isLive) yoloDetectionsCount.toString() else "0"
                )
                MetricLine(
                    "Completed inference FPS",
                    if (objectDetectionEnabled && isLive) {
                        "${String.format(Locale.US, "%.1f", uvcInferenceMetrics.completedInferenceFps)} FPS"
                    } else {
                        "0.0 FPS"
                    }
                )
                MetricLine("Analysis frame count", uvcInferenceMetrics.completedInferenceCount.toString())
                MetricLine("Dropped / skipped frames", uvcInferenceMetrics.droppedOrSkippedCount.toString())
                MetricLine("Conversion latency", "${uvcInferenceMetrics.lastConversionDurationMs} ms")
                MetricLine("Inference latency", "${uvcInferenceMetrics.lastInferenceDurationMs} ms")
                MetricLine(
                    "Last processed frame age",
                    uvcInferenceMetrics.lastProcessedFrameAgeMs?.let { "$it ms" } ?: "Unavailable"
                )
                MetricLine(
                    "Frame buffer size",
                    if (isLive && frame.byteCount > 0) {
                        "${frame.byteCount} B (${frame.width} x ${frame.height})"
                    } else {
                        "0 B"
                    }
                )
                MetricLine(
                    "Time since last valid frame",
                    frame.timeSinceLastValidFrameMs?.let { "$it ms" } ?: "Unavailable"
                )
                val combinedError = uvcState.lastError
                    ?: uvcInferenceMetrics.lastError
                    ?: detectorDiagnosticDetails
                    ?: "None"
                MetricLine(
                    "Last camera / inference error",
                    combinedError,
                    forceVertical = combinedError.length > 20
                )
                Text(
                    text = "Buffer ownership: ${frame.ownershipNote}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.supportingText
                )
            } else {
                MetricLine("Camera state", cameraStateLabel(cameraState))
                MetricLine("Selected source", sessionInfo.selectedSource.displayName)
                MetricLine(
                    "Active camera ID",
                    sessionInfo.activeCameraId?.let { "$it (${sessionInfo.activeLensFacingLabel})" } ?: "None"
                )
                MetricLine("Profile", sessionInfo.useCaseProfile.displayName)
                MetricLine(
                    "Frame dimensions",
                    if (frameDiagnostics.imageWidth > 0 && frameDiagnostics.imageHeight > 0) {
                        "${frameDiagnostics.imageWidth} x ${frameDiagnostics.imageHeight}"
                    } else {
                        "Waiting"
                    }
                )
                MetricLine(
                    "Received capture FPS",
                    "${String.format(Locale.US, "%.1f", frameDiagnostics.receivedFps)} FPS (${frameDiagnostics.receivedFrameCount} frames)"
                )
                MetricLine(
                    "Processed inference FPS",
                    "${String.format(Locale.US, "%.1f", frameDiagnostics.processedInferenceFps)} FPS (${frameDiagnostics.analyzedFrameCount} frames)"
                )
                MetricLine("Dropped / skipped frames", frameDiagnostics.droppedOrSkippedFrameCount.toString())
                MetricLine("Frame age", frameDiagnostics.frameAgeMs?.let { "$it ms" } ?: "Unavailable")
                MetricLine("Processing duration", "${frameDiagnostics.lastProcessingDurationMs} ms")
                MetricLine("Webcam disconnected", if (sessionInfo.isDisconnected) "Yes" else "No")
                MetricLine("Last camera error", sessionInfo.lastError ?: "None")

                if (objectDetectionEnabled) {
                    MetricLine("YOLO detector", "$detectorStatus ($yoloDetectionsCount objects)")
                }

                Text(
                    text = "Note: VisionEye throttles downstream AI inference to ~5 FPS; received capture FPS reflects camera delivery rate before throttling.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.supportingText
                )
            }
        }
    }
}

@Composable
private fun MetricLine(
    label: String,
    value: String,
    forceVertical: Boolean = false
) {
    val colors = VisionEyeTheme.colors
    val fontScale = LocalConfiguration.current.fontScale

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
    ) {
        val useVertical = forceVertical ||
            fontScale >= 1.15f ||
            maxWidth < 340.dp ||
            value.length > 22 ||
            label.length > 24

        if (useVertical) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primaryText,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.supportingText,
                    modifier = Modifier.weight(0.48f)
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primaryText,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(0.52f)
                )
            }
        }
    }
}

private fun cameraStateLabel(state: CameraState): String = when (state) {
    is CameraState.Idle -> "Idle"
    is CameraState.Initializing -> "Initializing"
    is CameraState.Streaming -> "Streaming"
    is CameraState.Paused -> "Paused"
    is CameraState.PermissionRequired -> "Permission required"
    is CameraState.Error -> "Error: ${state.message}"
}
