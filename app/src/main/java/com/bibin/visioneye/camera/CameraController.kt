package com.bibin.visioneye.camera

import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.DiagnosticFrameSummary
import com.bibin.visioneye.camera.frame.VisionFrameAnalyzer
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.DirectUvcBridge
import com.bibin.visioneye.core.contract.ModeAwareComponent
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * High-level state representing the camera subsystem.
 */
sealed interface CameraState {
    data object Idle : CameraState
    data object Initializing : CameraState
    data object Streaming : CameraState
    data object Paused : CameraState
    data class PermissionRequired(val rationaleNeeded: Boolean = false) : CameraState
    data class Error(val message: String, val cause: Throwable? = null) : CameraState
}

/**
 * Active camera hardware & diagnostic binding details exposed without masking fallbacks.
 */
data class ActiveCameraSessionInfo(
    val selectedSource: CameraSourceType = CameraSourceType.PHONE_BACK,
    val requestedCameraId: String? = null,
    val activeCameraId: String? = null,
    val activeLensFacingLabel: String = "None",
    val useCaseProfile: CameraUseCaseProfile = CameraUseCaseProfile.FULL_THREE_USE_CASES,
    val isExternalActive: Boolean = false,
    val isDisconnected: Boolean = false,
    val isDiagnosticObjectDetectionEnabled: Boolean = false,
    val awaitingFreshFrameForDetection: Boolean = false,
    val lastError: String? = null
)

/**
 * Architectural interface for the VisionEye camera pipeline.
 */
interface CameraController : ModeAwareComponent {
    val state: StateFlow<CameraState>
    val diagnostics: StateFlow<FrameAnalysisDiagnostics>
    val yoloState: StateFlow<com.bibin.visioneye.ai.YoloDebugState>

    val speechController: com.bibin.visioneye.speech.SpeechController?
        get() = null

    val readState: StateFlow<com.bibin.visioneye.read.ReadState>
        get() = MutableStateFlow(com.bibin.visioneye.read.ReadState.Searching)

    val pathState: StateFlow<com.bibin.visioneye.path.PathAssistanceState>
        get() = MutableStateFlow(com.bibin.visioneye.path.PathAssistanceState())

    val currencyState: StateFlow<com.bibin.visioneye.currency.CurrencyState>
        get() = MutableStateFlow(com.bibin.visioneye.currency.CurrencyState())

    val peopleState: StateFlow<com.bibin.visioneye.people.PeopleState>
        get() = MutableStateFlow(com.bibin.visioneye.people.PeopleState())

    val peopleRepository: com.bibin.visioneye.people.PeopleRepository?
        get() = null

    val enrollmentState: StateFlow<com.bibin.visioneye.people.EnrollmentState>
        get() = MutableStateFlow(com.bibin.visioneye.people.EnrollmentState())

    val activeSessionInfo: StateFlow<ActiveCameraSessionInfo>
        get() = MutableStateFlow(ActiveCameraSessionInfo())

    val usbDiagnostics: StateFlow<UsbHostDiagnosticSnapshot>
        get() = MutableStateFlow(UsbHostDiagnosticSnapshot())

    val cameraHardwareSnapshot: StateFlow<CameraHardwareSnapshot>
        get() = MutableStateFlow(CameraHardwareSnapshot())

    val externalFeasibilityState: StateFlow<ExternalCameraFeasibilityState>
        get() = MutableStateFlow(ExternalCameraFeasibilityState.USB_DEVICE_NOT_DETECTED)

    val diagnosticFrameSummary: StateFlow<DiagnosticFrameSummary>
        get() = MutableStateFlow(DiagnosticFrameSummary())

    val accessibilityDiagnostics: StateFlow<AccessibilityDiagnosticsState>
        get() = MutableStateFlow(AccessibilityDiagnosticsState())

    fun updateAccessibilityDiagnostics(diagnostics: AccessibilityDiagnosticsState) {}

    val isEnrollmentActive: Boolean
        get() = false

    fun startPersonEnrollment(name: String) {}
    fun stopPersonEnrollment() {}

    fun captureImage(
        onSuccess: (android.graphics.Bitmap) -> Unit,
        onError: (Throwable) -> Unit
    ) {}

    val hasPermission: Boolean
    fun checkCameraPermission(): Boolean

    override val supportedModes: Set<VisionMode>
        get() = setOf(
            VisionMode.NAVIGATE,
            VisionMode.PATH_ASSISTANCE,
            VisionMode.READ,
            VisionMode.CURRENCY,
            VisionMode.PEOPLE
        )

    fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider? = null
    )

    fun unbindCamera()
    fun startCamera()
    fun pauseCamera()
    fun stopCamera()
    fun setFrameAnalyzer(analyzer: FrameAnalyzer)
    fun setVisionFrameAnalyzer(analyzer: VisionFrameAnalyzer) {}
    fun clearFrameAnalyzer()
    fun scanAgain() {}
    fun capturePageNow() {}
    fun repeatReadText(): Boolean = false
    fun stopReading() {}
    fun retryObjectDetection() {}
    fun retryPathDetection() {}

    // Debug-only external camera diagnostic operations
    fun startDiagnosticMonitoring() {}
    fun stopDiagnosticMonitoring() {}
    fun refreshCameraDiagnostics() {}
    fun requestUsbDevicePermission(deviceName: String): Boolean = false

    fun startDiagnosticPreview(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider?,
        source: CameraSourceType,
        externalCameraId: String? = null,
        profile: CameraUseCaseProfile = CameraUseCaseProfile.PREVIEW_AND_ANALYSIS,
        enableObjectDetection: Boolean = false
    ) {}

    fun setDiagnosticObjectDetectionEnabled(enabled: Boolean) {}
    fun stopDiagnosticPreview() {}
    fun startDirectUvcFrameDiagnostics(bridge: DirectUvcBridge) {}
    fun stopDirectUvcFrameDiagnostics(bridge: DirectUvcBridge? = null) {}
    fun buildDiagnosticReport(): String = ""
}
