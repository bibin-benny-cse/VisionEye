package com.bibin.visioneye.ui.screens

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bibin.visioneye.camera.ActiveCameraSessionInfo
import com.bibin.visioneye.camera.CameraController
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.DiagnosticFrameSummary
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.DirectUvcBridgeFactory
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcDiscoveryCondition
import com.bibin.visioneye.camera.uvc.UvcRequestedResolution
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
import com.bibin.visioneye.voice.VoiceController
import java.util.Locale

/**
 * Debug-only diagnostic screen for evaluating USB OTG webcam compatibility through
 * Android USB Host, Camera2, and CameraX without altering production camera defaults.
 */
@Composable
fun CameraTestScreen(
    cameraController: CameraController,
    onBack: () -> Unit,
    voiceController: VoiceController? = null,
    modifier: Modifier = Modifier
) {
    val colors = VisionEyeTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val directUvcBridge = remember(context) { DirectUvcBridgeFactory.create(context) }

    val cameraState by cameraController.state.collectAsState()
    val frameDiagnostics by cameraController.diagnostics.collectAsState()
    val yoloState by cameraController.yoloState.collectAsState()
    val usbDiagnostics by cameraController.usbDiagnostics.collectAsState()
    val hardwareSnapshot by cameraController.cameraHardwareSnapshot.collectAsState()
    val activeSession by cameraController.activeSessionInfo.collectAsState()
    val feasibilityState by cameraController.externalFeasibilityState.collectAsState()
    val diagnosticFrameSummary by cameraController.diagnosticFrameSummary.collectAsState()
    val uvcState by directUvcBridge.uvcState.collectAsState()
    val accessibilityDiag by cameraController.accessibilityDiagnostics.collectAsState()
    val voiceDiagStateFlow = remember(voiceController) { voiceController?.diagnostics }
    val voiceDiag = if (voiceDiagStateFlow != null) voiceDiagStateFlow.collectAsState().value else null

    var selectedSource by remember { mutableStateOf(CameraSourceType.PHONE_BACK) }
    var selectedExternalId by remember { mutableStateOf<String?>(null) }
    var selectedProfile by remember { mutableStateOf(CameraUseCaseProfile.PREVIEW_AND_ANALYSIS) }
    var selectedUvcResolution by remember { mutableStateOf(UvcRequestedResolution.VGA_640X480) }
    var enableObjectDetection by remember { mutableStateOf(false) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
    var reportCopied by remember { mutableStateOf(false) }
    var hasCameraPermission by remember {
        mutableStateOf(cameraController.checkCameraPermission())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted) {
            cameraController.refreshCameraDiagnostics()
            directUvcBridge.refreshDevices()
        }
    }

    fun startSelectedPreview(sourceOverride: CameraSourceType = selectedSource) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (sourceOverride == CameraSourceType.DIRECT_UVC) {
            // Enforce single active camera source: stop CameraX before starting Direct UVC
            enableObjectDetection = false
            cameraController.stopDiagnosticPreview()
            cameraController.startDirectUvcFrameDiagnostics(directUvcBridge)
            directUvcBridge.startPreview(selectedUvcResolution)
            return
        }

        // Stop Direct UVC before binding any CameraX source
        directUvcBridge.stopPreview()
        cameraController.stopDirectUvcFrameDiagnostics(directUvcBridge)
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
        cameraController.stopDirectUvcFrameDiagnostics(directUvcBridge)
        directUvcBridge.stopMonitoring()
        cameraController.stopDiagnosticMonitoring()
        onBack()
    }

    DisposableEffect(lifecycleOwner) {
        cameraController.startDiagnosticMonitoring()
        directUvcBridge.startMonitoring()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    hasCameraPermission = cameraController.checkCameraPermission()
                    cameraController.refreshCameraDiagnostics()
                    directUvcBridge.refreshDevices()
                }
                Lifecycle.Event.ON_STOP -> {
                    enableObjectDetection = false
                    directUvcBridge.stopPreview()
                    cameraController.stopDirectUvcFrameDiagnostics(directUvcBridge)
                    cameraController.stopDiagnosticPreview()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.stopDirectUvcFrameDiagnostics(directUvcBridge)
            directUvcBridge.stopMonitoring()
            cameraController.stopDiagnosticMonitoring()
        }
    }

    LaunchedEffect(usbDiagnostics.lastUpdatedAtMs) {
        if (usbDiagnostics.lastUpdatedAtMs > 0L) {
            directUvcBridge.refreshDevices()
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
            usbSnapshot = usbDiagnostics,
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
                directUvcBridge.refreshDevices()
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

        // 5. Guidance if CameraX cannot use the connected webcam
        val externalBlocked = (usbDiagnostics.hasVideoClassDevice || hardwareSnapshot.externalCamera2Ids.isNotEmpty()) &&
            hardwareSnapshot.externalCameraXIds.isEmpty()
        if (externalBlocked || (selectedSource == CameraSourceType.EXTERNAL_USB && cameraState is CameraState.Error)) {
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
                        text = "Next step if CameraX does not support this webcam",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.primaryAction,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = "Required follow-up path: direct USB UVC streaming (if hardware supports UVC), common camera-frame abstraction, conversion to existing AI preprocessing input, and separate still capture handling for OCR.",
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
                    directUvcBridge.refreshDevices()
                } else {
                    directUvcBridge.stopPreview()
                    cameraController.stopDirectUvcFrameDiagnostics(directUvcBridge)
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
                    uvcState.sessionState == UvcSessionState.STREAMING
                ) {
                    directUvcBridge.startPreview(newRes)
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
                "${selectedSource.displayName} • ${selectedUvcResolution.label}"
            } else {
                "${selectedSource.displayName} • ${selectedProfile.displayName}"
            }
            VisionPrimaryButton(
                text = "Start preview",
                subtitle = startSubtitle,
                iconType = VisionIconType.OBSTACLE_DETECTION,
                onClick = { startSelectedPreview() }
            )

            if (selectedSource == CameraSourceType.DIRECT_UVC && !uvcState.hasUsbPermission) {
                VisionSecondaryButton(
                    text = "Request UVC USB permission",
                    subtitle = uvcState.connectedProductName ?: uvcState.connectedDeviceName ?: "Tap when webcam is attached via OTG",
                    iconType = VisionIconType.RETRY,
                    onClick = { directUvcBridge.requestUsbPermission() }
                )
            }

            VisionSecondaryButton(
                text = "Stop camera",
                iconType = VisionIconType.BACK,
                onClick = {
                    enableObjectDetection = false
                    directUvcBridge.stopPreview()
                    cameraController.stopDirectUvcFrameDiagnostics(directUvcBridge)
                    cameraController.stopDiagnosticPreview()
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

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .clip(RoundedCornerShape(10.dp))
                ) {
                    if (selectedSource == CameraSourceType.DIRECT_UVC) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx -> directUvcBridge.createPreviewView(ctx) }
                        )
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

                        if (enableObjectDetection &&
                            !activeSession.awaitingFreshFrameForDetection &&
                            yoloState.isReady &&
                            yoloState.detections.isNotEmpty()
                        ) {
                            DetectionOverlay(
                                detections = yoloState.detections,
                                streamWidth = frameDiagnostics.imageWidth,
                                streamHeight = frameDiagnostics.imageHeight,
                                selectedAlerts = yoloState.relevantObstacles.ifEmpty { yoloState.selectedAlerts },
                                leftZoneBoundary = yoloState.spatialConfig.leftZoneBoundary,
                                rightZoneBoundary = yoloState.spatialConfig.rightZoneBoundary,
                                showZoneGuides = true
                            )
                        }
                    }
                }

                // Test object detection toggle (disabled for PREVIEW_ONLY and DIRECT_UVC feasibility test)
                val canTestDetection = selectedSource != CameraSourceType.DIRECT_UVC &&
                    selectedProfile != CameraUseCaseProfile.PREVIEW_ONLY
                VisionSecondaryButton(
                    text = if (enableObjectDetection) "Test object detection: On" else "Test object detection: Off",
                    subtitle = when {
                        selectedSource == CameraSourceType.DIRECT_UVC ->
                            "Out of scope for this Direct UVC feasibility step; inspecting UVC stream and raw frame metadata only"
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
                retryLabel = "Retry UVC preview",
                onRetry = { startSelectedPreview(CameraSourceType.DIRECT_UVC) }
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
            diagnosticFrameSummary = diagnosticFrameSummary,
            usbSnapshot = usbDiagnostics,
            uvcState = uvcState,
            yoloState = yoloState,
            objectDetectionEnabled = enableObjectDetection,
            voiceDiagnostics = voiceDiag,
            accessibilityDiagnostics = accessibilityDiag
        )

        // 11. Copy Diagnostic Report
        VisionSecondaryButton(
            text = if (reportCopied) "Diagnostic report copied" else "Copy diagnostic report",
            iconType = if (reportCopied) VisionIconType.CHECK else VisionIconType.READ_TEXT,
            onClick = {
                val report = buildString {
                    append(cameraController.buildDiagnosticReport())
                    appendLine()
                    append(directUvcBridge.formatDiagnosticReportSection())
                    voiceDiag?.let { vd ->
                        appendLine()
                        appendLine("Voice coordination:")
                        appendLine(
                            "  state=${vd.recognitionState} sessionId=${vd.activeSessionId} " +
                                "micPerm=${vd.microphonePermissionGranted} suspended=${vd.speechSuspendedForListening} " +
                                "listening=${vd.listeningActive} offlineAvail=${vd.offlineRecognitionAvailable}"
                        )
                        appendLine(
                            "  commandType=${vd.lastCommandType ?: "None"} outcome=${vd.lastCommandOutcome ?: "None"} " +
                                "error=${vd.lastRecognitionError ?: "None"} termReason=${vd.lastSessionTerminationReason ?: "None"}"
                        )
                    }
                }
                clipboardManager.setText(AnnotatedString(report))
                reportCopied = true
            }
        )
    }
}

@Composable
private fun FeasibilityStatusSection(
    feasibilityState: ExternalCameraFeasibilityState,
    selectedSource: CameraSourceType,
    usbSnapshot: UsbHostDiagnosticSnapshot,
    uvcState: UvcDiagnosticState
) {
    val (bannerText, severity) = if (selectedSource == CameraSourceType.DIRECT_UVC) {
        val condition = uvcState.resolveDiscoveryCondition(usbSnapshot)
        when (condition) {
            UvcDiscoveryCondition.STREAMING_FRAMES ->
                "Direct UVC frames received (${uvcState.frameMetadata.receivedFrameCount})" to VisionStatusSeverity.SUCCESS
            UvcDiscoveryCondition.CAMERA_OPENED_NO_FRAMES ->
                condition.summary to VisionStatusSeverity.ACTIVE
            UvcDiscoveryCondition.READY_IDLE ->
                when (uvcState.sessionState) {
                    UvcSessionState.CONNECTING,
                    UvcSessionState.WAITING_USB_PERMISSION -> uvcState.statusMessage to VisionStatusSeverity.ACTIVE
                    UvcSessionState.UNSUPPORTED_IN_BUILD -> uvcState.statusMessage to VisionStatusSeverity.WARNING
                    else -> condition.summary to VisionStatusSeverity.ACTIVE
                }
            UvcDiscoveryCondition.CAMERA_OPEN_FAILED ->
                (uvcState.lastError ?: condition.summary) to VisionStatusSeverity.ERROR
            UvcDiscoveryCondition.CAMERA_PERMISSION_MISSING,
            UvcDiscoveryCondition.USB_PERMISSION_REQUIRED,
            UvcDiscoveryCondition.ANDROID_UVC_LIBRARY_NOT_DISCOVERED ->
                condition.summary to VisionStatusSeverity.WARNING
            UvcDiscoveryCondition.ANDROID_NO_USB_DEVICE,
            UvcDiscoveryCondition.ANDROID_USB_NO_VIDEO_INTERFACE ->
                if (uvcState.sessionState == UvcSessionState.DISCONNECTED) {
                    (uvcState.lastError ?: condition.summary) to VisionStatusSeverity.ERROR
                } else {
                    condition.summary to VisionStatusSeverity.WARNING
                }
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
                                text = "USB audio class interface: ${if (dev.hasAudioClassInterface) "Present" else "Not found"}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (dev.hasAudioClassInterface) colors.primaryAction else colors.supportingText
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
    selectedUvcResolution: UvcRequestedResolution,
    uvcState: UvcDiagnosticState,
    onSelectSource: (CameraSourceType) -> Unit,
    onSelectProfile: (CameraUseCaseProfile) -> Unit,
    onSelectUvcResolution: (UvcRequestedResolution) -> Unit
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
                Text(
                    text = "Direct UVC target resolution",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.primaryAction
                )

                UvcRequestedResolution.entries.forEach { res ->
                    SourceOptionButton(
                        label = res.label,
                        selected = selectedUvcResolution == res,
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
    diagnosticFrameSummary: DiagnosticFrameSummary,
    usbSnapshot: UsbHostDiagnosticSnapshot,
    uvcState: UvcDiagnosticState,
    yoloState: com.bibin.visioneye.ai.YoloDebugState,
    objectDetectionEnabled: Boolean,
    voiceDiagnostics: com.bibin.visioneye.voice.VoiceCoordinationDiagnostics? = null,
    accessibilityDiagnostics: com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState = com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState()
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

            if (selectedSource == CameraSourceType.DIRECT_UVC) {
                val activeSourceLabel = frameDiagnostics.source?.displayName
                    ?: if (uvcState.sessionState == UvcSessionState.STREAMING) {
                        "USB webcam (Direct UVC)"
                    } else {
                        "None"
                    }
                val latestFrameError = diagnosticFrameSummary.lastError
                    ?: uvcState.frameMetadata.lastFrameError
                    ?: uvcState.lastError
                    ?: "None"

                MetricLine("Selected camera source", selectedSource.displayName)
                MetricLine("Active camera source", activeSourceLabel)
                MetricLine(
                    "Android USB host available",
                    if (usbSnapshot.isUsbHostSupported && usbSnapshot.usbManagerAvailable) "Yes" else "No"
                )
                MetricLine("UsbManager device count", usbSnapshot.rawDeviceCount.toString())
                MetricLine(
                    "Android CAMERA permission",
                    if (usbSnapshot.hasCameraPermission) "Granted" else "Not granted"
                )
                MetricLine(
                    "USB webcam product name",
                    uvcState.connectedProductName ?: uvcState.connectedDeviceName ?: "None"
                )
                MetricLine(
                    "USB VID / PID",
                    if (uvcState.vendorIdHex != null && uvcState.productIdHex != null) {
                        "${uvcState.vendorIdHex} / ${uvcState.productIdHex}"
                    } else {
                        "N/A"
                    }
                )
                MetricLine("USB interface classes", uvcState.interfaceClassesSummary)
                MetricLine("Video interface available", if (uvcState.hasVideoInterface) "Yes" else "No")
                MetricLine("Audio interface available", if (uvcState.hasAudioInterface) "Yes" else "No")
                MetricLine("USB device permission", if (uvcState.hasUsbPermission) "Granted" else "Not granted")
                MetricLine(
                    "USBMonitor registration",
                    if (uvcState.isUvcMonitorRegistered) "Registered" else "Not registered"
                )
                MetricLine(
                    "UVC library device discovery",
                    "Lib=${uvcState.libraryDiscoveredDeviceCount} | Android UVC=${uvcState.androidUvcDeviceCount}"
                )
                MetricLine("UVC connection state", uvcState.sessionState.label)
                MetricLine("Active session generation", uvcState.activeSessionGeneration.toString())
                MetricLine(
                    "Last attach/detach event",
                    uvcState.lastAttachDetachEvent ?: usbSnapshot.lastEventSummary ?: "None"
                )
                MetricLine("Frame delivery session state", uvcState.frameMetadata.deliverySessionState.label)
                MetricLine("Negotiated resolution", uvcState.negotiatedResolutionLabel)
                MetricLine("Transport format", uvcState.frameMetadata.transportFormatLabel)
                MetricLine("Decoded callback format", uvcState.frameMetadata.formatLabel)
                MetricLine(
                    "Supported UVC sizes",
                    uvcState.supportedPreviewSizes.take(5).ifEmpty { listOf("Unqueried") }.joinToString(", ")
                )
                MetricLine(
                    "UVC callback frame",
                    if (uvcState.frameMetadata.width > 0 && uvcState.frameMetadata.height > 0) {
                        "${uvcState.frameMetadata.width} x ${uvcState.frameMetadata.height} (${uvcState.frameMetadata.byteCount} B)"
                    } else {
                        "Waiting"
                    }
                )
                MetricLine("Raw UVC callback count", uvcState.frameMetadata.rawCallbackCount.toString())
                MetricLine("Valid VisionFrame count", uvcState.frameMetadata.validVisionFrameCount.toString())
                MetricLine("Dispatcher-received frame count", frameDiagnostics.receivedFrameCount.toString())
                MetricLine("Diagnostic consumer-processed count", diagnosticFrameSummary.processedCount.toString())
                MetricLine(
                    "Dropped / rejected frames",
                    "UVC: ${uvcState.frameMetadata.rejectedOrDroppedFrameCount} | Dispatcher: ${frameDiagnostics.droppedOrSkippedFrameCount}"
                )
                MetricLine("Frame age", frameDiagnostics.frameAgeMs?.let { "$it ms" } ?: "Unavailable")
                MetricLine(
                    "Actual received FPS",
                    "UVC: ${String.format(Locale.US, "%.1f", uvcState.frameMetadata.receivedFps)} FPS | " +
                        "Dispatcher: ${String.format(Locale.US, "%.1f", frameDiagnostics.receivedFps)} FPS"
                )
                MetricLine("Last failure reason", latestFrameError)
                Text(
                    text = "Buffer ownership: ${uvcState.frameMetadata.ownershipNote}",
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
                    val tr = yoloState.trackingDiagnostics
                    val sc = yoloState.spatialConfig
                    MetricLine("YOLO detector", "${yoloState.statusMessage} (${yoloState.detections.size} objects)")
                    MetricLine(
                        "Zone boundaries",
                        "${String.format(Locale.US, "%.2f", sc.leftZoneBoundary)} / ${String.format(Locale.US, "%.2f", sc.rightZoneBoundary)}"
                    )
                    MetricLine(
                        "Tracks (conf/active)",
                        "${tr.confirmedTrackCount} / ${tr.activeTrackCount} (missing=${tr.missingTrackCount}, expired=${tr.expiredTrackCount})"
                    )
                    MetricLine(
                        "Relevance (rel/sel/sup)",
                        "${tr.relevantObstacleCount} / ${tr.selectedAlertCount} / ${tr.suppressedCandidateCount} (speech=${tr.speechEligibleCount})"
                    )
                    val ann = yoloState.announcementDiagnostics
                    MetricLine(
                        "Announcements (dup/exp/intr)",
                        "${ann.duplicateSuppressionCount} / ${ann.expiredAnnouncementCount} / ${ann.interruptedAnnouncementCount} (age=${ann.lastAnnouncementAgeMs?.let { "${it}ms" } ?: "-"})"
                    )
                    MetricLine(
                        "Speech state (acc/start/done)",
                        "${ann.latestAcceptedMessage ?: "-"} | ${ann.latestStartedMessage ?: "-"} | ${ann.lastCompletedMessage ?: "-"}"
                    )
                    tr.candidateDiagnostics.firstOrNull()?.let { cand ->
                        MetricLine(
                            "Top candidate #${cand.trackId ?: "?"}",
                            "#${cand.rankingPosition} ${cand.canonicalClassName} [${cand.semanticCategory.displayName}] ${cand.priority}/${cand.relevanceState}"
                        )
                    }
                    tr.spatialAssessments.firstOrNull()?.let { sa ->
                        MetricLine(
                            "Primary track #${sa.trackId ?: "?"}",
                            "${sa.rawDirection}->${sa.stabilizedDirection}, area=${String.format(Locale.US, "%.2f", sa.apparentArea)}, overlap=${sa.centerOverlapPercent}%, bot=${String.format(Locale.US, "%.2f", sa.bottomEdge)}, ${sa.proximity}/${sa.uncertainty}"
                        )
                    }
                    val vis = yoloState.visibilityDiagnostics
                    MetricLine(
                        "Visibility",
                        "${vis.status.displayLabel} (luma=${vis.meanLuma?.let { String.format(Locale.US, "%.1f", it) } ?: "-"}, std=${vis.lumaStdDev?.let { String.format(Locale.US, "%.1f", it) } ?: "-"}, warn=${vis.warningActive})"
                    )
                    val perf = yoloState.performanceDiagnostics
                    val buf = perf.bufferStats
                    if (perf.sampleCount == 0 && perf.failedInferenceCount == 0L) {
                        MetricLine("Performance", "Collecting samples... (window=${perf.windowCapacity})")
                    } else {
                        MetricLine(
                            "Performance (conv/pre/ten/inf/post/tot)",
                            "${String.format(Locale.US, "%.1f", perf.lastFrameConversionMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.lastPreprocessingMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.lastTensorPreparationMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.lastInferenceMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.lastPostprocessingMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.lastTotalAnalysisMs)} ms"
                        )
                        MetricLine(
                            "Source frame & rotation",
                            "${perf.lastSourceWidth}x${perf.lastSourceHeight} @ ${perf.lastFrameRotationDegrees}°"
                        )
                        MetricLine(
                            "Latency (avg/med/p95 inf)",
                            "${String.format(Locale.US, "%.1f", perf.avgInferenceMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.medianInferenceMs)} / " +
                                "${String.format(Locale.US, "%.1f", perf.p95InferenceMs)} ms (n=${perf.sampleCount})"
                        )
                        MetricLine(
                            "Rate & frame age",
                            "${String.format(Locale.US, "%.1f", perf.successfulInferenceFps)} inf FPS | " +
                                "age=${perf.lastFrameAgeMs?.let { "$it ms" } ?: "-"} (${perf.lastFrameAgeSourceLabel})"
                        )
                        MetricLine(
                            "Buffers (alloc / reuse)",
                            "src=${perf.sourceConversionBitmapAllocations}/${perf.sourceConversionBitmapReuses}, " +
                                "rotAlloc=${buf.intermediateRotationBitmapAllocations}, " +
                                "bmp=${buf.reusableLetterboxBitmapAllocations}/${buf.letterboxBitmapReuses}, " +
                                "pix=${buf.pixelScratchArrayAllocations}/${buf.pixelScratchArrayReuses}, " +
                                "in=${buf.inputBufferAllocations}/${buf.inputBufferReuses}, " +
                                "out=${buf.outputBufferAllocations}/${buf.outputBufferReuses}"
                        )
                        if (buf.lastBufferReallocationReason != null) {
                            MetricLine("Last buffer alloc reason", buf.lastBufferReallocationReason)
                        }
                    }
                }

                MetricLine(
                    "Accessibility & haptics",
                    "keepAwake=${accessibilityDiagnostics.keepScreenOnActive}, hapticPref=${accessibilityDiagnostics.hapticPreferenceEnabled}, sysHaptic=${accessibilityDiagnostics.systemHapticAvailable}, last=${accessibilityDiagnostics.latestHapticEvent?.name ?: "-"}"
                )

                voiceDiagnostics?.let { vd ->
                    MetricLine(
                        "Voice session #${vd.activeSessionId}",
                        "${vd.recognitionState} (micPerm=${vd.microphonePermissionGranted}, suspended=${vd.speechSuspendedForListening}, active=${vd.listeningActive})"
                    )
                    MetricLine(
                        "Voice outcome",
                        "${vd.lastCommandType ?: "-"} -> ${vd.lastCommandOutcome ?: "-"} (${vd.lastSessionTerminationReason ?: "-"})"
                    )
                    if (vd.lastRecognitionError != null) {
                        MetricLine("Voice error", vd.lastRecognitionError)
                    }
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
private fun MetricLine(label: String, value: String) {
    val colors = VisionEyeTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.supportingText,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.primaryText,
            fontWeight = FontWeight.SemiBold
        )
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
