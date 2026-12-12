package com.bibin.visioneye.camera

import android.content.Context
import android.view.View
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.ai.benchmark.BenchmarkUiState
import com.bibin.visioneye.ai.benchmark.SchedulerBenchmarkMode
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.BoundedPipelineMetrics
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.source.ActiveCameraConsumer
import com.bibin.visioneye.camera.source.GlobalCameraSource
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
 * User-facing lifecycle states shared across all global camera consumers.
 */
enum class CameraSessionLifecycleState(val userStatusMessage: String) {
    IDLE("Camera off"),
    INITIALIZING("Starting camera"),
    WAITING_FOR_PERMISSION("Waiting for permission"),
    WAITING_FOR_FRAMES("Waiting for camera"),
    ACTIVE("Assistance active"),
    PAUSED("Assistance paused"),
    UNSUPPORTED_SOURCE("This mode does not support the selected camera yet. Return Home to use the phone camera."),
    UNAVAILABLE("Camera unavailable"),
    ERROR("Camera unavailable")
}

/**
 * Authoritative snapshot of the global camera preference, active consumer, and acquisition state.
 */
data class GlobalCameraState(
    val selectedSource: GlobalCameraSource = GlobalCameraSource.PHONE_CAMERA,
    val activeSource: GlobalCameraSource? = null,
    val activeConsumer: ActiveCameraConsumer = ActiveCameraConsumer.NONE,
    val lifecycleState: CameraSessionLifecycleState = CameraSessionLifecycleState.IDLE,
    val userStatusMessage: String = CameraSessionLifecycleState.IDLE.userStatusMessage,
    val isPausedByUser: Boolean = false,
    val isUsbWebcamAttached: Boolean = false,
    val attachedWebcamName: String? = null,
    val availableWebcams: List<UvcUsbDeviceIdentity> = emptyList(),
    val hasCameraPermission: Boolean = true,
    val hasUsbPermission: Boolean = false,
    val diagnosticOverrideSource: CameraSourceType? = null,
    val lastError: String? = null
) {
    val isSelectedSourceSupportedByActiveConsumer: Boolean
        get() = selectedSource == GlobalCameraSource.PHONE_CAMERA ||
            activeConsumer == ActiveCameraConsumer.NONE ||
            activeConsumer.supportsDirectUvc
}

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

    val globalCameraState: StateFlow<GlobalCameraState>
        get() = MutableStateFlow(GlobalCameraState())

    val benchmarkState: StateFlow<BenchmarkUiState>
        get() = MutableStateFlow(BenchmarkUiState())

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

    // Global camera source preference and shared session lifecycle operations
    fun createDirectUvcPreviewView(context: Context): View = View(context)
    fun detachDirectUvcPreviewView(view: View) {}
    fun toggleGlobalCameraSource(): GlobalCameraSource = globalCameraState.value.selectedSource
    fun startHomeUsbMonitoring() {}
    fun stopHomeUsbMonitoring() {}
    fun startCameraSession(
        consumer: ActiveCameraConsumer,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider? = null
    ) {}
    fun stopCameraSession() {}
    fun pauseAssistance() {}
    fun resumeAssistance() {}
    fun retryCamera() {}
    fun requestUsbPermission(): Boolean = false
    fun handleAppBackgroundStop() {}
    fun handleAppForegroundStart() {}

    // Debug-only external camera diagnostic operations
    fun startDiagnosticMonitoring() {}
    fun stopDiagnosticMonitoring() {}
    fun refreshCameraDiagnostics() {}
    fun requestUsbDevicePermission(deviceName: String): Boolean = false
    fun selectDiagnosticUvcDevice(deviceName: String) {}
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

    // Developer-only performance benchmarking controls
    fun refreshBenchmarkTelemetry() {}
    fun toggleBenchmarkThreadOption(threadCount: Int) {}
    fun setBenchmarkLiveThreadCount(threadCount: Int) {}
    fun setBenchmarkLiveComparisonRepeats(repeats: Int) {}
    fun setBenchmarkSchedulerMode(mode: SchedulerBenchmarkMode) {}
    fun setBenchmarkSustainedDurationSeconds(seconds: Int) {}
    fun startControlledBenchmark(warmupIterations: Int = 10, measuredIterations: Int = 50): Boolean = false
    fun startAbTensorBenchmark(warmupIterations: Int = 10, measuredIterations: Int = 50): Boolean = false
    fun startSameFrameCameraAbComparison(): Boolean = false
    fun startLiveCameraBenchmark(warmupSeconds: Int = 10, measuredSeconds: Int = 60): Boolean = false
    fun startLiveThreadComparisonBenchmark(warmupSeconds: Int = 10, measuredSeconds: Int = 30): Boolean = false
    fun startSustainedThermalBenchmark(warmupSeconds: Int = 10, measuredSeconds: Int? = null): Boolean = false
    fun setBackendComparisonRepeats(repeats: Int) {}
    fun checkGpuCompatibility(): Boolean = false
    fun startControlledBackendComparison(warmupIterations: Int = 10, measuredIterations: Int = 50): Boolean = false
    fun startSameFrameBackendVerification(): Boolean = false
    fun startLiveBackendComparison(warmupSeconds: Int = 10, measuredSeconds: Int = 60): Boolean = false
    fun startSustainedGpuBenchmark(warmupSeconds: Int = 10, measuredSeconds: Int? = null): Boolean = false
    fun cancelBenchmark() {}
    fun buildBenchmarkReport(): String = ""
}
