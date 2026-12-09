package com.bibin.visioneye.camera

import android.content.Context
import android.view.View
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.BoundedPipelineMetrics
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.source.MobilityCameraSourcePreference
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcResolution
import com.bibin.visioneye.camera.uvc.UvcUsbDeviceIdentity
import com.bibin.visioneye.core.contract.ModeAwareComponent
import com.bibin.visioneye.core.mode.VisionMode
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
 * High-level user-facing state for Obstacle Detection ([VisionMode.NAVIGATE]) acquisition
 * across Phone Camera (CameraX) and USB Webcam (Direct UVC).
 */
enum class MobilityCameraStatus(val label: String) {
    IDLE("Ready"),
    INITIALIZING("Starting camera"),
    WAITING_USB_PERMISSION("Waiting for USB permission"),
    PERMISSION_REQUIRED("Permission needed"),
    WAITING_FOR_FRAMES("Waiting for frames"),
    STREAMING("Camera streaming"),
    PAUSED("Paused"),
    UNAVAILABLE("Camera unavailable"),
    ERROR("Camera error")
}

/**
 * Snapshot of the user's persisted mobility camera preference alongside the live acquisition state.
 */
data class MobilityCameraUiState(
    val preferredSource: MobilityCameraSourcePreference = MobilityCameraSourcePreference.PHONE_CAMERA,
    val activeSource: MobilityCameraSourcePreference? = null,
    val status: MobilityCameraStatus = MobilityCameraStatus.IDLE,
    val statusMessage: String = "Ready",
    val isPaused: Boolean = false,
    val isUsbWebcamAttached: Boolean = false,
    val attachedWebcamName: String? = null,
    val availableWebcams: List<UvcUsbDeviceIdentity> = emptyList(),
    val hasCameraPermission: Boolean = true,
    val hasUsbPermission: Boolean = false,
    val requestedResolution: UvcResolution = UvcResolution.DEFAULT_CONSERVATIVE,
    val negotiatedResolution: UvcResolution? = null,
    val supportedResolutions: List<UvcResolution> = emptyList(),
    val isStreamStalled: Boolean = false,
    val lastError: String? = null
)

/**
 * Architectural interface for the VisionEye camera pipeline.
 */
interface CameraController : ModeAwareComponent {
    val state: StateFlow<CameraState>
    val diagnostics: StateFlow<FrameAnalysisDiagnostics>
    val yoloState: StateFlow<com.bibin.visioneye.ai.YoloDebugState>

    val perceptionHealth: StateFlow<PerceptionHealthSnapshot>
        get() = MutableStateFlow(PerceptionHealthSnapshot())

    val speechController: com.bibin.visioneye.speech.SpeechController?
        get() = null

    val readState: StateFlow<com.bibin.visioneye.read.ReadState>
        get() = MutableStateFlow(com.bibin.visioneye.read.ReadState.Searching)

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

    val uvcPipelineMetrics: StateFlow<BoundedPipelineMetrics>
        get() = MutableStateFlow(BoundedPipelineMetrics())

    val uvcState: StateFlow<UvcDiagnosticState>
        get() = MutableStateFlow(UvcDiagnosticState())

    val mobilityCameraState: StateFlow<MobilityCameraUiState>
        get() = MutableStateFlow(MobilityCameraUiState())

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
    fun clearFrameAnalyzer()
    fun scanAgain() {}
    fun capturePageNow() {}

    // Centralized Direct UVC preview & Mobility source lifecycle operations
    fun createDirectUvcPreviewView(context: Context): View = View(context)
    fun detachDirectUvcPreviewView(view: View) {}
    fun startMobilityAssistance(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider? = null
    ) {}
    fun stopMobilityAssistance() {}
    fun pauseMobilityAssistance() {}
    fun resumeMobilityAssistance() {}
    fun selectMobilityCameraSource(source: MobilityCameraSourcePreference) {}
    fun selectMobilityUvcDevice(deviceName: String) {}
    fun selectMobilityUvcResolution(resolution: UvcResolution) {}
    fun retryMobilityCamera() {}
    fun requestMobilityUsbPermission(): Boolean = false

    // Debug-only external camera diagnostic operations
    fun startDiagnosticMonitoring() {}
    fun stopDiagnosticMonitoring() {}
    fun refreshCameraDiagnostics() {}
    fun requestUsbDevicePermission(deviceName: String): Boolean = false
    fun refreshDiagnosticUvcDevices() {}
    fun requestDiagnosticUsbPermission(): Boolean = false
    fun startDiagnosticUvcPreview(requestedResolution: UvcResolution) {}
    fun selectDiagnosticUvcResolution(resolution: UvcResolution) {}
    fun retryDiagnosticUvcConnection() {}
    fun stopDiagnosticUvcPreview() {}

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
    fun attachDirectUvcSession(sessionId: Long, isStreaming: Boolean, isDetectionEnabled: Boolean) {}
    fun syncDirectUvcDiagnosticState(selectedSource: CameraSourceType, uvcState: UvcDiagnosticState) {}
    fun submitDirectUvcFrame(frame: CameraFrame) {}
    fun refreshPerceptionHealth() {}
    fun buildDiagnosticReport(): String = ""
}
