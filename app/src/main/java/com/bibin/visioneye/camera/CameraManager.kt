package com.bibin.visioneye.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraManager as PlatformCamera2Manager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState as CameraXCameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.ai.YoloV8Detector
import com.bibin.visioneye.camera.external.CameraHardwareInspector
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.CameraXFrameAdapter
import com.bibin.visioneye.camera.frame.DiagnosticFrameConsumer
import com.bibin.visioneye.camera.frame.DiagnosticFrameSummary
import com.bibin.visioneye.camera.frame.VisionFrameAnalyzer
import com.bibin.visioneye.camera.frame.VisionFrameSource
import com.bibin.visioneye.camera.usb.UsbDiagnosticsMonitor
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.DirectUvcBridge
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.currency.CurrencyCoordinator
import com.bibin.visioneye.currency.CurrencyState
import com.bibin.visioneye.people.PeopleCoordinator
import com.bibin.visioneye.people.PeopleState
import com.bibin.visioneye.read.ReadCoordinator
import com.bibin.visioneye.read.ReadState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Concrete CameraX-backed controller for the VisionEye camera subsystem.
 *
 * Defaults strictly to [CameraSelector.DEFAULT_BACK_CAMERA] with [CameraUseCaseProfile.FULL_THREE_USE_CASES]
 * for all production assistance modes, while providing reversible source selection and diagnostics for
 * debug USB external-camera feasibility verification.
 */
class CameraManager(
    private val context: Context,
    targetAnalysisFps: Double = 5.0,
    val objectDetector: ObjectDetector = YoloV8Detector(context),
    val pathSegmenter: com.bibin.visioneye.path.PathSurfaceSegmenter = com.bibin.visioneye.path.BiSeNetV2PathSegmenter(context),
    override val speechController: com.bibin.visioneye.speech.SpeechController? = null,
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisionEye-FrameAnalyzer").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    }
) : CameraController {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bindingGeneration = AtomicLong(0L)

    private val _state = MutableStateFlow<CameraState>(CameraState.Idle)
    override val state: StateFlow<CameraState> = _state.asStateFlow()

    val frameScheduler = FrameScheduler(targetFps = targetAnalysisFps)
    val frameDispatcher = FrameAnalysisDispatcher(scheduler = frameScheduler)
    val diagnosticFrameConsumer = DiagnosticFrameConsumer()

    override val diagnostics: StateFlow<FrameAnalysisDiagnostics> = frameDispatcher.diagnostics
    override val diagnosticFrameSummary: StateFlow<DiagnosticFrameSummary> = diagnosticFrameConsumer.summary

    val yoloAnalyzer = YoloFrameAnalyzer(
        detector = objectDetector,
        speechController = speechController,
        initializeEagerly = false,
        diagnosticsProvider = { frameDispatcher.diagnostics.value }
    )
    override val yoloState: StateFlow<YoloDebugState> = yoloAnalyzer.yoloState

    val readCoordinator = ReadCoordinator(speechController = speechController)
    override val readState: StateFlow<ReadState> = readCoordinator.readState

    val pathAnalyzer = com.bibin.visioneye.path.PathFrameAnalyzer(
        segmenter = pathSegmenter,
        speechController = speechController
    )
    override val pathState: StateFlow<com.bibin.visioneye.path.PathAssistanceState> = pathAnalyzer.pathState

    val currencyCoordinator = CurrencyCoordinator(
        context = context,
        speechController = speechController,
        initExecutor = analysisExecutor
    )
    override val currencyState: StateFlow<CurrencyState> = currencyCoordinator.currencyState

    override val peopleRepository: com.bibin.visioneye.people.PeopleRepository =
        com.bibin.visioneye.people.LocalFilePeopleRepository(context.filesDir)

    val faceDetector: com.bibin.visioneye.people.FaceDetector =
        com.bibin.visioneye.people.MlKitFaceDetector()

    val embeddingModel: com.bibin.visioneye.people.FaceEmbeddingModel =
        com.bibin.visioneye.people.MobileFaceNetEmbeddingModel(context)

    val peopleCoordinator = com.bibin.visioneye.people.PeopleCoordinator(
        faceDetector = faceDetector,
        embeddingModel = embeddingModel,
        repository = peopleRepository,
        speechController = speechController
    )
    override val peopleState: StateFlow<PeopleState> = peopleCoordinator.peopleState

    val enrollmentCoordinator = com.bibin.visioneye.people.EnrollmentCoordinator(
        faceDetector = faceDetector,
        embeddingModel = embeddingModel,
        repository = peopleRepository,
        speechController = speechController
    )
    override val enrollmentState: StateFlow<com.bibin.visioneye.people.EnrollmentState> =
        enrollmentCoordinator.enrollmentState

    private val hardwareInspector = CameraHardwareInspector(appContext)
    private val platformCamera2Manager: PlatformCamera2Manager? =
        appContext.getSystemService(Context.CAMERA_SERVICE) as? PlatformCamera2Manager

    private val usbMonitor = UsbDiagnosticsMonitor(appContext) { usbSnap ->
        mainHandler.post { handleUsbSnapshotChanged(usbSnap) }
    }

    override val usbDiagnostics: StateFlow<UsbHostDiagnosticSnapshot> = usbMonitor.snapshot

    private val _cameraHardwareSnapshot = MutableStateFlow(CameraHardwareSnapshot())
    override val cameraHardwareSnapshot: StateFlow<CameraHardwareSnapshot> =
        _cameraHardwareSnapshot.asStateFlow()

    private val _activeSessionInfo = MutableStateFlow(ActiveCameraSessionInfo())
    override val activeSessionInfo: StateFlow<ActiveCameraSessionInfo> =
        _activeSessionInfo.asStateFlow()

    private val _externalFeasibilityState = MutableStateFlow(ExternalCameraFeasibilityState.USB_DEVICE_NOT_DETECTED)
    override val externalFeasibilityState: StateFlow<ExternalCameraFeasibilityState> =
        _externalFeasibilityState.asStateFlow()

    private val _accessibilityDiagnostics = MutableStateFlow(
        com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState()
    )
    override val accessibilityDiagnostics: StateFlow<com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState> =
        _accessibilityDiagnostics.asStateFlow()

    override fun updateAccessibilityDiagnostics(
        diagnostics: com.bibin.visioneye.ui.accessibility.AccessibilityDiagnosticsState
    ) {
        _accessibilityDiagnostics.value = diagnostics
    }

    @Volatile
    private var isDiagnosticSessionActive = false
    @Volatile
    private var diagnosticSource: CameraSourceType = CameraSourceType.PHONE_BACK
    @Volatile
    private var diagnosticExternalCameraId: String? = null
    @Volatile
    private var diagnosticProfile: CameraUseCaseProfile = CameraUseCaseProfile.PREVIEW_AND_ANALYSIS
    @Volatile
    private var diagnosticObjectDetectionRequested = false
    @Volatile
    private var isCamera2CallbackRegistered = false
    @Volatile
    private var activeDirectUvcBridge: DirectUvcBridge? = null
    @Volatile
    private var isIntentionalCameraRelease = false
    @Volatile
    private var hasAnnouncedCameraUnavailable = false
    @Volatile
    private var streamingStartedAtUptimeMs = 0L

    private val frameStallWatchdogRunnable = object : Runnable {
        override fun run() {
            if (_state.value !is CameraState.Streaming ||
                isDiagnosticSessionActive ||
                currentActiveMode != VisionMode.NAVIGATE
            ) {
                return
            }
            val now = SystemClock.uptimeMillis()
            if (now > 0L) {
                val diag = frameDispatcher.diagnostics.value
                val stalledNoFirstFrame = diag.receivedFrameCount == 0L &&
                    streamingStartedAtUptimeMs > 0L &&
                    (now - streamingStartedAtUptimeMs) > FRAME_STALL_TIMEOUT_MS
                val stalledMidStream = diag.lastValidFrameTimestampMs > 0L &&
                    (now - diag.lastValidFrameTimestampMs) > FRAME_STALL_TIMEOUT_MS
                if (stalledNoFirstFrame || stalledMidStream) {
                    yoloAnalyzer.onFrameStalled(announce = true)
                }
            }
            mainHandler.postDelayed(this, FRAME_WATCHDOG_INTERVAL_MS)
        }
    }

    private val camera2AvailabilityCallback = object : PlatformCamera2Manager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            mainHandler.post { refreshCameraDiagnostics() }
        }

        override fun onCameraUnavailable(cameraId: String) {
            mainHandler.post {
                val active = _activeSessionInfo.value
                val sessionOpen = _state.value is CameraState.Streaming || _state.value is CameraState.Initializing
                if (isDiagnosticSessionActive &&
                    sessionOpen &&
                    active.isExternalActive &&
                    active.activeCameraId == cameraId
                ) {
                    val stillListed = try {
                        platformCamera2Manager?.cameraIdList?.contains(cameraId) == true
                    } catch (_: Throwable) {
                        true
                    }
                    if (stillListed) {
                        // Camera2 emits onCameraUnavailable when any client (including VisionEye)
                        // opens the camera; do not treat in-use status as physical disconnection.
                        Log.d(TAG, "Camera2 onCameraUnavailable($cameraId) ignored while camera remains open and enumerated.")
                        refreshCameraDiagnostics()
                    } else {
                        handleExternalCameraDisconnected(cameraId)
                    }
                } else {
                    refreshCameraDiagnostics()
                }
            }
        }
    }

    private var _isEnrollmentActive: Boolean = false
    override val isEnrollmentActive: Boolean
        get() = _isEnrollmentActive

    private var currentActiveMode: VisionMode = VisionMode.NAVIGATE

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var currentLifecycleOwner: LifecycleOwner? = null
    private var currentSurfaceProvider: Preview.SurfaceProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var imageCapture: ImageCapture? = null
    private var observedCameraStateLiveData: LiveData<CameraXCameraState>? = null
    private var observedCameraStateObserver: Observer<CameraXCameraState>? = null

    init {
        readCoordinator.captureProvider = { onSuccess, onError ->
            captureImage(onSuccess, onError)
        }
        frameDispatcher.onFirstFrameReceivedListener = {
            mainHandler.post {
                onFirstDiagnosticOrSessionFrameArrived()
            }
        }
    }

    override fun startPersonEnrollment(name: String) {
        _isEnrollmentActive = true
        yoloAnalyzer.reset("Face enrollment started")
        pathAnalyzer.reset("Face enrollment started")
        readCoordinator.deactivate()
        currencyCoordinator.deactivate()
        peopleCoordinator.deactivate()
        enrollmentCoordinator.startEnrollment(name)
        setFrameAnalyzer(enrollmentCoordinator.frameAnalyzer)
        Log.d(TAG, "startPersonEnrollment: enrollment frame analyzer attached and active.")
    }

    override fun stopPersonEnrollment() {
        _isEnrollmentActive = false
        enrollmentCoordinator.stopEnrollment()
        when (currentActiveMode) {
            VisionMode.NAVIGATE -> {
                yoloAnalyzer.activateSession()
                setVisionFrameAnalyzer(yoloAnalyzer)
                yoloAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = false)
            }
            VisionMode.PATH_ASSISTANCE -> {
                pathAnalyzer.activateSession()
                setVisionFrameAnalyzer(pathAnalyzer)
                pathAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = false)
            }
            VisionMode.READ -> {
                readCoordinator.activate()
                setFrameAnalyzer(readCoordinator.frameAnalyzer)
            }
            VisionMode.PEOPLE -> {
                peopleCoordinator.activate()
                setFrameAnalyzer(peopleCoordinator.frameAnalyzer)
            }
            VisionMode.CURRENCY -> {
                currencyCoordinator.activate()
                setFrameAnalyzer(currencyCoordinator.frameAnalyzer)
            }
            else -> clearFrameAnalyzer()
        }
        Log.d(TAG, "stopPersonEnrollment: restored analyzer for mode $currentActiveMode.")
    }

    override val hasPermission: Boolean
        get() = checkCameraPermission()

    override fun checkCameraPermission(): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted && _state.value !is CameraState.PermissionRequired) {
            _state.value = CameraState.PermissionRequired()
        }
        return granted
    }

    override fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider?
    ) {
        isDiagnosticSessionActive = false
        diagnosticObjectDetectionRequested = false
        bindCameraInternal(
            lifecycleOwner = lifecycleOwner,
            surfaceProvider = surfaceProvider,
            source = CameraSourceType.PHONE_BACK,
            externalCameraId = null,
            profile = CameraUseCaseProfile.FULL_THREE_USE_CASES,
            isDiagnostic = false,
            enableObjectDetection = false
        )
    }

    override fun startDiagnosticMonitoring() {
        usbMonitor.startMonitoring()
        if (!isCamera2CallbackRegistered) {
            try {
                platformCamera2Manager?.registerAvailabilityCallback(camera2AvailabilityCallback, mainHandler)
                isCamera2CallbackRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to register Camera2 AvailabilityCallback", t)
            }
        }
        refreshCameraDiagnostics()
    }

    override fun stopDiagnosticMonitoring() {
        stopDirectUvcFrameDiagnostics()
        stopDiagnosticPreview()
        usbMonitor.stopMonitoring()
        if (isCamera2CallbackRegistered) {
            try {
                platformCamera2Manager?.unregisterAvailabilityCallback(camera2AvailabilityCallback)
            } catch (t: Throwable) {
                Log.w(TAG, "Error unregistering Camera2 AvailabilityCallback", t)
            } finally {
                isCamera2CallbackRegistered = false
            }
        }
    }

    override fun refreshCameraDiagnostics() {
        val usbSnap = usbMonitor.refresh()
        val cachedProvider = cameraProvider
        if (cachedProvider != null) {
            updateHardwareAndFeasibilitySnapshot(usbSnap, cachedProvider)
            return
        }

        // Update Camera2 immediately even before ProcessCameraProvider resolves
        _cameraHardwareSnapshot.value = hardwareInspector.inspect(null)
        recomputeFeasibility()

        val future = ProcessCameraProvider.getInstance(appContext)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                updateHardwareAndFeasibilitySnapshot(usbMonitor.snapshot.value, provider)
            } catch (t: Throwable) {
                Log.w(TAG, "ProcessCameraProvider unavailable during inspection", t)
                _cameraHardwareSnapshot.value = hardwareInspector.inspect(null).copy(
                    inspectionError = "CameraX provider error: ${t.localizedMessage ?: t.javaClass.simpleName}"
                )
                recomputeFeasibility()
            }
        }, ContextCompat.getMainExecutor(appContext))
    }

    override fun requestUsbDevicePermission(deviceName: String): Boolean {
        return usbMonitor.requestPermission(deviceName)
    }

    override fun startDiagnosticPreview(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider?,
        source: CameraSourceType,
        externalCameraId: String?,
        profile: CameraUseCaseProfile,
        enableObjectDetection: Boolean
    ) {
        // Ensure Direct UVC never shares frame delivery with CameraX
        stopDirectUvcFrameDiagnostics()
        // Release previous active camera cleanly before switching source or profile
        releaseCurrentBindingsOnly()

        isDiagnosticSessionActive = true
        diagnosticSource = source
        diagnosticExternalCameraId = externalCameraId
        diagnosticProfile = profile
        diagnosticObjectDetectionRequested = enableObjectDetection && profile != CameraUseCaseProfile.PREVIEW_ONLY

        _activeSessionInfo.value = ActiveCameraSessionInfo(
            selectedSource = source,
            requestedCameraId = externalCameraId,
            activeCameraId = null,
            activeLensFacingLabel = "Binding...",
            useCaseProfile = profile,
            isExternalActive = false,
            isDisconnected = false,
            isDiagnosticObjectDetectionEnabled = diagnosticObjectDetectionRequested,
            awaitingFreshFrameForDetection = diagnosticObjectDetectionRequested,
            lastError = null
        )

        bindCameraInternal(
            lifecycleOwner = lifecycleOwner,
            surfaceProvider = surfaceProvider,
            source = source,
            externalCameraId = externalCameraId,
            profile = profile,
            isDiagnostic = true,
            enableObjectDetection = diagnosticObjectDetectionRequested
        )
    }

    override fun setDiagnosticObjectDetectionEnabled(enabled: Boolean) {
        if (!isDiagnosticSessionActive) return
        val allowDetection = enabled && diagnosticProfile != CameraUseCaseProfile.PREVIEW_ONLY
        diagnosticObjectDetectionRequested = allowDetection

        if (!allowDetection) {
            clearFrameAnalyzer()
            yoloAnalyzer.reset("Diagnostic detection disabled")
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                isDiagnosticObjectDetectionEnabled = false,
                awaitingFreshFrameForDetection = false
            )
            return
        }

        val hasFreshFrames = frameDispatcher.diagnostics.value.receivedFrameCount > 0L
        if (_state.value is CameraState.Streaming && hasFreshFrames) {
            yoloAnalyzer.activateSession()
            setVisionFrameAnalyzer(yoloAnalyzer)
            yoloAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = false)
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                isDiagnosticObjectDetectionEnabled = true,
                awaitingFreshFrameForDetection = false
            )
        } else {
            // Defer attaching YOLO & obstacle speech until at least 1 fresh frame arrives
            clearFrameAnalyzer()
            yoloAnalyzer.reset("Awaiting fresh diagnostic frame")
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                isDiagnosticObjectDetectionEnabled = true,
                awaitingFreshFrameForDetection = true
            )
        }
    }

    override fun stopDiagnosticPreview() {
        val wasDiagnostic = isDiagnosticSessionActive
        stopDirectUvcFrameDiagnostics()
        isDiagnosticSessionActive = false
        diagnosticObjectDetectionRequested = false
        diagnosticSource = CameraSourceType.PHONE_BACK
        diagnosticExternalCameraId = null
        diagnosticProfile = CameraUseCaseProfile.FULL_THREE_USE_CASES
        if (wasDiagnostic) {
            stopCamera()
            _activeSessionInfo.value = ActiveCameraSessionInfo()
            recomputeFeasibility()
        }
    }

    override fun startDirectUvcFrameDiagnostics(bridge: DirectUvcBridge) {
        if (activeDirectUvcBridge !== bridge) {
            activeDirectUvcBridge?.setFrameSink(null)
        }
        // Enforce single active camera source: release CameraX before attaching Direct UVC
        releaseCurrentBindingsOnly()
        diagnosticFrameConsumer.reset()

        isDiagnosticSessionActive = true
        diagnosticSource = CameraSourceType.DIRECT_UVC
        diagnosticExternalCameraId = null
        diagnosticProfile = CameraUseCaseProfile.PREVIEW_ONLY
        diagnosticObjectDetectionRequested = false

        val uvcDeviceName = bridge.uvcState.value.connectedDeviceName
        frameDispatcher.setActiveSource(VisionFrameSource.DIRECT_UVC, uvcDeviceName)
        frameDispatcher.clearAnalyzers()
        // Phase 2B: diagnostic-only consumer; never attach YOLO or speech alerts for UVC
        frameDispatcher.addVisionAnalyzer(diagnosticFrameConsumer)

        _state.value = CameraState.Idle
        _activeSessionInfo.value = ActiveCameraSessionInfo(
            selectedSource = CameraSourceType.DIRECT_UVC,
            requestedCameraId = uvcDeviceName,
            activeCameraId = null,
            activeLensFacingLabel = "Direct UVC (Debug)",
            useCaseProfile = CameraUseCaseProfile.PREVIEW_ONLY,
            isExternalActive = false,
            isDisconnected = false,
            isDiagnosticObjectDetectionEnabled = false,
            awaitingFreshFrameForDetection = false,
            lastError = null
        )
        activeDirectUvcBridge = bridge
        bridge.setFrameSink { frame ->
            frameDispatcher.dispatchFrame(frame)
        }
        Log.i(USB_LOG_TAG, "Attached Direct UVC diagnostic sink (device=${uvcDeviceName ?: "none"})")
        recomputeFeasibility()
    }

    override fun stopDirectUvcFrameDiagnostics(bridge: DirectUvcBridge?) {
        val targetBridge = bridge ?: activeDirectUvcBridge
        targetBridge?.setFrameSink(null)
        if (bridge == null || activeDirectUvcBridge === bridge) {
            activeDirectUvcBridge = null
        }
        if (diagnosticSource == CameraSourceType.DIRECT_UVC) {
            Log.i(USB_LOG_TAG, "Detached Direct UVC diagnostic sink")
            isDiagnosticSessionActive = false
            diagnosticObjectDetectionRequested = false
            diagnosticSource = CameraSourceType.PHONE_BACK
            diagnosticExternalCameraId = null
            diagnosticProfile = CameraUseCaseProfile.FULL_THREE_USE_CASES
            frameDispatcher.clearAnalyzers()
            frameScheduler.reset()
            frameDispatcher.resetDiagnostics()
            frameDispatcher.setActiveSource(VisionFrameSource.CAMERAX_BACK, null)
            diagnosticFrameConsumer.reset()
            _activeSessionInfo.value = ActiveCameraSessionInfo()
            recomputeFeasibility()
        }
    }

    private fun onFirstDiagnosticOrSessionFrameArrived() {
        val currentSession = _activeSessionInfo.value
        if (isDiagnosticSessionActive &&
            diagnosticSource != CameraSourceType.DIRECT_UVC &&
            diagnosticObjectDetectionRequested &&
            diagnosticProfile != CameraUseCaseProfile.PREVIEW_ONLY &&
            _state.value is CameraState.Streaming
        ) {
            yoloAnalyzer.activateSession()
            setVisionFrameAnalyzer(yoloAnalyzer)
            yoloAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = false)
            if (currentSession.awaitingFreshFrameForDetection) {
                _activeSessionInfo.value = currentSession.copy(
                    awaitingFreshFrameForDetection = false
                )
            }
        }
        recomputeFeasibility()
    }

    private fun bindCameraInternal(
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider?,
        source: CameraSourceType,
        externalCameraId: String?,
        profile: CameraUseCaseProfile,
        isDiagnostic: Boolean,
        enableObjectDetection: Boolean
    ) {
        if (source != CameraSourceType.DIRECT_UVC) {
            activeDirectUvcBridge?.setFrameSink(null)
            activeDirectUvcBridge = null
        }
        currentLifecycleOwner = lifecycleOwner
        if (surfaceProvider != null) {
            currentSurfaceProvider = surfaceProvider
        }

        if (!checkCameraPermission()) {
            Log.w(TAG, "Cannot bind camera: CAMERA permission not granted")
            _state.value = CameraState.PermissionRequired()
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                selectedSource = source,
                activeCameraId = null,
                isExternalActive = false,
                lastError = "Camera permission not granted"
            )
            if (!isDiagnostic) {
                yoloAnalyzer.onCameraUnavailable("Camera permission not granted", announce = false)
                pathAnalyzer.onCameraUnavailable("Camera permission not granted")
                announceCameraUnavailableOnce("Camera permission is required for visual assistance.")
            }
            recomputeFeasibility()
            return
        }

        isIntentionalCameraRelease = false
        stopFrameStallWatchdog()
        val generation = bindingGeneration.incrementAndGet()
        _state.value = CameraState.Initializing

        val cameraProviderFuture = ProcessCameraProvider.getInstance(appContext)
        cameraProviderFuture.addListener({
            // Guard against stale async callbacks when user switched source or stopped before init completed
            if (generation != bindingGeneration.get()) {
                Log.d(TAG, "Ignoring stale camera binding callback (gen=$generation)")
                return@addListener
            }

            try {
                val provider = cameraProviderFuture.get()
                cameraProvider = provider
                updateHardwareAndFeasibilitySnapshot(usbMonitor.snapshot.value, provider)

                val selector: CameraSelector
                var resolvedExternalId: String? = null
                if (source == CameraSourceType.DIRECT_UVC) {
                    val err = "Direct UVC source must use the debug direct UVC backend rather than CameraX."
                    failBindingWithoutFallback(source, null, profile, err)
                    return@addListener
                } else if (source == CameraSourceType.EXTERNAL_USB) {
                    val availableExternalIds = _cameraHardwareSnapshot.value.externalCameraXIds
                    resolvedExternalId = externalCameraId ?: availableExternalIds.firstOrNull()
                    if (resolvedExternalId == null) {
                        val err = "USB webcam is not exposed through CameraX on this device."
                        failBindingWithoutFallback(source, null, profile, err)
                        return@addListener
                    }
                    selector = CameraHardwareInspector.buildSelectorForCameraId(resolvedExternalId)
                    if (!provider.hasCamera(selector)) {
                        val err = "Selected external CameraX device (id=$resolvedExternalId) is not available."
                        failBindingWithoutFallback(source, resolvedExternalId, profile, err)
                        return@addListener
                    }
                } else {
                    if (!provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        val err = "Rear-facing camera not found on this device."
                        failBindingWithoutFallback(source, null, profile, err)
                        return@addListener
                    }
                    selector = CameraSelector.DEFAULT_BACK_CAMERA
                }

                frameScheduler.reset()
                frameDispatcher.resetDiagnostics()
                frameDispatcher.setActiveSource(
                    source = CameraXFrameAdapter.resolveSource(source == CameraSourceType.EXTERNAL_USB),
                    sourceId = resolvedExternalId
                )

                imageAnalysis?.clearAnalyzer()
                provider.unbindAll()

                val useCases = mutableListOf<UseCase>()

                val preview = Preview.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .build()
                currentSurfaceProvider?.let { providerTarget ->
                    preview.setSurfaceProvider(providerTarget)
                }
                useCases.add(preview)

                if (profile != CameraUseCaseProfile.PREVIEW_ONLY) {
                    val analysisUseCase = ImageAnalysis.Builder()
                        .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .build()
                        .also { analysis ->
                            analysis.setAnalyzer(analysisExecutor, frameDispatcher)
                        }
                    imageAnalysis = analysisUseCase
                    useCases.add(analysisUseCase)
                } else {
                    imageAnalysis = null
                }

                if (profile == CameraUseCaseProfile.FULL_THREE_USE_CASES) {
                    val captureUseCase = ImageCapture.Builder()
                        .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                    imageCapture = captureUseCase
                    useCases.add(captureUseCase)
                } else {
                    imageCapture = null
                }

                if (isDiagnostic) {
                    // Start clean; only attach YOLO once fresh analysis frames are actually arriving
                    clearFrameAnalyzer()
                    yoloAnalyzer.reset()
                    pathAnalyzer.reset()
                    if (!enableObjectDetection) {
                        readCoordinator.deactivate()
                        currencyCoordinator.deactivate()
                        peopleCoordinator.deactivate()
                    }
                } else if (_isEnrollmentActive) {
                    setFrameAnalyzer(enrollmentCoordinator.frameAnalyzer)
                } else {
                    when (currentActiveMode) {
                        VisionMode.NAVIGATE -> {
                            pathAnalyzer.reset("NAVIGATE active")
                            yoloAnalyzer.activateSession()
                            setVisionFrameAnalyzer(yoloAnalyzer)
                            yoloAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = true)
                        }
                        VisionMode.PATH_ASSISTANCE -> {
                            yoloAnalyzer.reset("PATH_ASSISTANCE active")
                            readCoordinator.deactivate()
                            currencyCoordinator.deactivate()
                            peopleCoordinator.deactivate()
                            pathAnalyzer.activateSession()
                            setVisionFrameAnalyzer(pathAnalyzer)
                            pathAnalyzer.ensureInitializedAsync(analysisExecutor, announceOnReady = true)
                        }
                        VisionMode.READ -> {
                            readCoordinator.activate()
                            setFrameAnalyzer(readCoordinator.frameAnalyzer)
                        }
                        VisionMode.PEOPLE -> {
                            peopleCoordinator.activate()
                            setFrameAnalyzer(peopleCoordinator.frameAnalyzer)
                        }
                        VisionMode.CURRENCY -> {
                            currencyCoordinator.activate()
                            setFrameAnalyzer(currencyCoordinator.frameAnalyzer)
                        }
                        else -> clearFrameAnalyzer()
                    }
                }

                val boundCamera = provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    *useCases.toTypedArray()
                )

                val actualId = CameraHardwareInspector.extractCamera2Id(boundCamera.cameraInfo)
                val actualFacing = boundCamera.cameraInfo.lensFacing
                val isActualExternal = CameraHardwareInspector.isCameraXExternal(actualFacing)

                if (source == CameraSourceType.EXTERNAL_USB && !isActualExternal) {
                    provider.unbindAll()
                    imageAnalysis?.clearAnalyzer()
                    imageAnalysis = null
                    imageCapture = null
                    val err = "Refused silent fallback: bound camera (id=$actualId) is not external."
                    failBindingWithoutFallback(source, resolvedExternalId, profile, err)
                    return@addListener
                }

                camera = boundCamera
                frameDispatcher.setActiveSource(
                    source = CameraXFrameAdapter.resolveSource(isActualExternal),
                    sourceId = actualId
                )
                attachCameraXStateObserver(
                    boundCamera = boundCamera,
                    lifecycleOwner = lifecycleOwner,
                    generation = generation,
                    cameraId = actualId,
                    isExternal = isActualExternal
                )
                _state.value = CameraState.Streaming
                hasAnnouncedCameraUnavailable = false
                streamingStartedAtUptimeMs = SystemClock.uptimeMillis()
                if (!isDiagnostic && currentActiveMode == VisionMode.NAVIGATE) {
                    startFrameStallWatchdog()
                }
                _activeSessionInfo.value = ActiveCameraSessionInfo(
                    selectedSource = source,
                    requestedCameraId = resolvedExternalId,
                    activeCameraId = actualId,
                    activeLensFacingLabel = CameraHardwareInspector.cameraXLensFacingLabel(actualFacing),
                    useCaseProfile = profile,
                    isExternalActive = isActualExternal,
                    isDisconnected = false,
                    isDiagnosticObjectDetectionEnabled = isDiagnostic && enableObjectDetection,
                    awaitingFreshFrameForDetection = isDiagnostic && enableObjectDetection,
                    lastError = null
                )
                recomputeFeasibility()
                Log.d(TAG, "Camera bound: source=$source id=$actualId profile=$profile")
            } catch (t: Throwable) {
                if (generation != bindingGeneration.get()) return@addListener
                val err = "Camera binding failed (${profile.displayName}): ${t.localizedMessage ?: t.javaClass.simpleName}"
                Log.e(TAG, err, t)
                failBindingWithoutFallback(source, externalCameraId, profile, err, t)
            }
        }, ContextCompat.getMainExecutor(appContext))
    }

    private fun failBindingWithoutFallback(
        source: CameraSourceType,
        requestedId: String?,
        profile: CameraUseCaseProfile,
        errorMsg: String,
        cause: Throwable? = null
    ) {
        stopFrameStallWatchdog()
        camera = null
        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        imageCapture = null
        clearFrameAnalyzer()
        if (isDiagnosticSessionActive) {
            yoloAnalyzer.reset()
            pathAnalyzer.reset()
        } else {
            yoloAnalyzer.onCameraUnavailable(errorMsg, announce = false)
            pathAnalyzer.onCameraUnavailable(errorMsg)
            announceCameraUnavailableOnce("Camera unavailable. Visual assistance stopped.")
        }
        _state.value = CameraState.Error(errorMsg, cause)
        _activeSessionInfo.value = ActiveCameraSessionInfo(
            selectedSource = source,
            requestedCameraId = requestedId,
            activeCameraId = null,
            activeLensFacingLabel = "None",
            useCaseProfile = profile,
            isExternalActive = false,
            isDisconnected = false,
            isDiagnosticObjectDetectionEnabled = false,
            awaitingFreshFrameForDetection = false,
            lastError = errorMsg
        )
        recomputeFeasibility()
    }

    private fun attachCameraXStateObserver(
        boundCamera: Camera,
        lifecycleOwner: LifecycleOwner,
        generation: Long,
        cameraId: String?,
        isExternal: Boolean
    ) {
        detachCameraXStateObserver()
        val liveData = boundCamera.cameraInfo.cameraState
        val observer = Observer<CameraXCameraState> { camState ->
            if (generation != bindingGeneration.get()) return@Observer
            val err = camState.error
            if (err == null) {
                if (!isDiagnosticSessionActive &&
                    !isIntentionalCameraRelease &&
                    camState.type == CameraXCameraState.Type.CLOSED &&
                    _state.value is CameraState.Streaming &&
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    handleProductionCameraFailure("Camera closed unexpectedly.")
                }
                return@Observer
            }

            val idLabel = cameraId ?: "unavailable"
            Log.w(TAG, "CameraX state error for id=$idLabel (type=${camState.type}, code=${err.code})")
            if (isDiagnosticSessionActive && isExternal) {
                val cameraMissing = cameraId != null && try {
                    platformCamera2Manager?.cameraIdList?.contains(cameraId) == false
                } catch (_: Throwable) {
                    false
                }
                if (cameraId != null && (cameraMissing || err.code == CameraXCameraState.ERROR_CAMERA_FATAL_ERROR)) {
                    handleExternalCameraDisconnected(cameraId)
                } else {
                    val msg = if (err.code == CameraXCameraState.ERROR_CAMERA_FATAL_ERROR) {
                        "Fatal CameraX error on external camera (id=$idLabel, code=${err.code})"
                    } else {
                        "CameraX error on external camera id=$idLabel (code=${err.code})"
                    }
                    _state.value = CameraState.Error(msg)
                    _activeSessionInfo.value = _activeSessionInfo.value.copy(lastError = msg)
                }
            } else if (!isDiagnosticSessionActive && !isIntentionalCameraRelease) {
                val shouldFailSession = err.code != CameraXCameraState.ERROR_OTHER_RECOVERABLE_ERROR ||
                    camState.type == CameraXCameraState.Type.CLOSED ||
                    camState.type == CameraXCameraState.Type.CLOSING
                if (shouldFailSession) {
                    val msg = when (err.code) {
                        CameraXCameraState.ERROR_CAMERA_IN_USE,
                        CameraXCameraState.ERROR_MAX_CAMERAS_IN_USE ->
                            "Camera is in use by another app or exceeded camera limit (code=${err.code})."
                        CameraXCameraState.ERROR_CAMERA_DISABLED,
                        CameraXCameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED ->
                            "Camera access is disabled by device settings (code=${err.code})."
                        else ->
                            "Camera device error (id=$idLabel, code=${err.code})."
                    }
                    handleProductionCameraFailure(msg)
                }
            }
        }
        observedCameraStateLiveData = liveData
        observedCameraStateObserver = observer
        liveData.observe(lifecycleOwner, observer)
    }

    private fun handleProductionCameraFailure(errorMessage: String) {
        Log.e(TAG, "Production camera failure: $errorMessage")
        stopFrameStallWatchdog()
        bindingGeneration.incrementAndGet()
        detachCameraXStateObserver()
        clearFrameAnalyzer()
        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        imageCapture = null
        camera = null
        frameScheduler.reset()
        yoloAnalyzer.onCameraUnavailable(errorMessage, announce = false)
        pathAnalyzer.onCameraUnavailable(errorMessage)
        _state.value = CameraState.Error(errorMessage)
        _activeSessionInfo.value = _activeSessionInfo.value.copy(
            activeCameraId = null,
            activeLensFacingLabel = "None",
            isExternalActive = false,
            lastError = errorMessage
        )
        announceCameraUnavailableOnce("Camera unavailable. Visual assistance stopped.")
    }

    private fun announceCameraUnavailableOnce(message: String) {
        if (hasAnnouncedCameraUnavailable) return
        hasAnnouncedCameraUnavailable = true
        speechController?.submit(
            com.bibin.visioneye.speech.SpeechEvent(
                message = message,
                source = com.bibin.visioneye.speech.SpeechSource.SYSTEM,
                priority = com.bibin.visioneye.speech.SpeechPriority.NORMAL,
                mode = currentActiveMode,
                deduplicationKey = "camera_unavailable_${message.lowercase()}"
            )
        )
    }

    private fun startFrameStallWatchdog() {
        stopFrameStallWatchdog()
        mainHandler.postDelayed(frameStallWatchdogRunnable, FRAME_WATCHDOG_INTERVAL_MS)
    }

    private fun stopFrameStallWatchdog() {
        mainHandler.removeCallbacks(frameStallWatchdogRunnable)
    }

    private fun detachCameraXStateObserver() {
        val liveData = observedCameraStateLiveData
        val observer = observedCameraStateObserver
        if (liveData != null && observer != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                liveData.removeObserver(observer)
            } else {
                mainHandler.post { liveData.removeObserver(observer) }
            }
        }
        observedCameraStateLiveData = null
        observedCameraStateObserver = null
    }

    private fun handleUsbSnapshotChanged(usbSnapshot: UsbHostDiagnosticSnapshot) {
        val active = _activeSessionInfo.value
        val activeExtId = active.activeCameraId
        if (isDiagnosticSessionActive && active.isExternalActive && activeExtId != null) {
            val detached = usbSnapshot.lastEventSummary?.startsWith("USB detached:") == true ||
                (!usbSnapshot.hasAnyUsbDevice && try {
                    platformCamera2Manager?.cameraIdList?.contains(activeExtId) == false
                } catch (_: Throwable) {
                    false
                })
            if (detached) {
                handleExternalCameraDisconnected(activeExtId)
                return
            }
        }
        refreshCameraDiagnostics()
    }

    private fun handleExternalCameraDisconnected(cameraId: String) {
        Log.w(TAG, "External USB camera disconnected during active session (id=$cameraId)")
        val current = _activeSessionInfo.value
        releaseCurrentBindingsOnly()
        val msg = "External USB webcam disconnected (cameraId=$cameraId)"
        _state.value = CameraState.Error(msg)
        _activeSessionInfo.value = current.copy(
            activeCameraId = null,
            activeLensFacingLabel = "Disconnected",
            isExternalActive = false,
            isDisconnected = true,
            isDiagnosticObjectDetectionEnabled = false,
            awaitingFreshFrameForDetection = false,
            lastError = msg
        )
        refreshCameraDiagnostics()
    }

    private fun updateHardwareAndFeasibilitySnapshot(
        usbSnapshot: UsbHostDiagnosticSnapshot,
        provider: ProcessCameraProvider?
    ) {
        _cameraHardwareSnapshot.value = hardwareInspector.inspect(provider)
        recomputeFeasibility(usbSnapshot = usbSnapshot)
    }

    private fun recomputeFeasibility(
        usbSnapshot: UsbHostDiagnosticSnapshot = usbMonitor.snapshot.value
    ) {
        val hw = _cameraHardwareSnapshot.value
        val active = _activeSessionInfo.value
        _externalFeasibilityState.value = CameraHardwareInspector.resolveExternalFeasibilityState(
            usbSnapshot = usbSnapshot,
            hardwareSnapshot = hw,
            selectedSource = if (isDiagnosticSessionActive) diagnosticSource else active.selectedSource,
            cameraState = _state.value,
            frameDiagnostics = frameDispatcher.diagnostics.value,
            isExternalActiveSession = active.isExternalActive
        )
    }

    private fun releaseCurrentBindingsOnly() {
        isIntentionalCameraRelease = true
        stopFrameStallWatchdog()
        bindingGeneration.incrementAndGet()
        detachCameraXStateObserver()
        clearFrameAnalyzer()
        yoloAnalyzer.reset("Camera bindings released")
        pathAnalyzer.reset("Camera bindings released")
        readCoordinator.deactivate()
        currencyCoordinator.deactivate()
        peopleCoordinator.deactivate()

        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        imageCapture = null
        cameraProvider?.unbindAll()
        camera = null
        frameScheduler.reset()
        frameDispatcher.resetDiagnostics()
    }

    override fun unbindCamera() {
        try {
            releaseCurrentBindingsOnly()
            currentSurfaceProvider = null

            if (_state.value is CameraState.Streaming || _state.value is CameraState.Initializing) {
                _state.value = CameraState.Idle
            }
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                activeCameraId = null,
                activeLensFacingLabel = "None",
                isExternalActive = false,
                awaitingFreshFrameForDetection = false
            )
            recomputeFeasibility()
            Log.d(TAG, "Camera unbind and analyzer release complete.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unbind camera", e)
            _state.value = CameraState.Error(
                message = "Failed to unbind camera: ${e.localizedMessage}",
                cause = e
            )
        }
    }

    override fun startCamera() {
        hasAnnouncedCameraUnavailable = false
        val owner = currentLifecycleOwner
        if (owner != null) {
            if (isDiagnosticSessionActive) {
                startDiagnosticPreview(
                    lifecycleOwner = owner,
                    surfaceProvider = currentSurfaceProvider,
                    source = diagnosticSource,
                    externalCameraId = diagnosticExternalCameraId,
                    profile = diagnosticProfile,
                    enableObjectDetection = diagnosticObjectDetectionRequested
                )
            } else {
                bindCamera(owner, currentSurfaceProvider)
            }
        } else {
            Log.d(TAG, "startCamera requested with no active LifecycleOwner.")
        }
    }

    override fun retryObjectDetection() {
        if (currentActiveMode == VisionMode.NAVIGATE && !isDiagnosticSessionActive) {
            yoloAnalyzer.activateSession()
            yoloAnalyzer.retryInitialization(analysisExecutor)
        }
    }

    override fun retryPathDetection() {
        if (currentActiveMode == VisionMode.PATH_ASSISTANCE && !isDiagnosticSessionActive) {
            pathAnalyzer.activateSession()
            pathAnalyzer.retryInitialization(analysisExecutor)
        }
    }

    override fun pauseCamera() {
        try {
            releaseCurrentBindingsOnly()
            _state.value = CameraState.Paused
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                activeCameraId = null,
                isExternalActive = false
            )
            Log.d(TAG, "Camera paused.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pause camera", e)
        }
    }

    override fun stopCamera() {
        unbindCamera()
        currentLifecycleOwner = null
        _state.value = CameraState.Idle
    }

    override fun setFrameAnalyzer(analyzer: FrameAnalyzer) {
        frameDispatcher.clearAnalyzers()
        frameDispatcher.addAnalyzer(analyzer)
    }

    override fun setVisionFrameAnalyzer(analyzer: VisionFrameAnalyzer) {
        frameDispatcher.clearAnalyzers()
        frameDispatcher.addVisionAnalyzer(analyzer)
    }

    override fun clearFrameAnalyzer() {
        frameDispatcher.clearAnalyzers()
    }

    override fun scanAgain() {
        readCoordinator.scanAgain()
    }

    override fun capturePageNow() {
        readCoordinator.capturePageNow()
    }

    override fun repeatReadText(): Boolean {
        return readCoordinator.repeatReading()
    }

    override fun stopReading() {
        readCoordinator.stopReading()
    }

    fun setTargetAnalysisFps(fps: Double) {
        frameScheduler.targetFps = fps
    }

    override fun captureImage(
        onSuccess: (Bitmap) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val capture = imageCapture
        if (capture == null) {
            onError(IllegalStateException("ImageCapture is not bound or initialized"))
            return
        }

        capture.takePicture(
            analysisExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(imageProxy: ImageProxy) {
                    try {
                        val rotationDegrees = imageProxy.imageInfo.rotationDegrees
                        val bitmap = imageProxy.toBitmap()
                        val uprightBitmap = if (rotationDegrees != 0) {
                            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                            if (rotated != bitmap) {
                                bitmap.recycle()
                            }
                            rotated
                        } else {
                            bitmap
                        }
                        onSuccess(uprightBitmap)
                    } catch (t: Throwable) {
                        onError(t)
                    } finally {
                        imageProxy.close()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    onError(exception)
                }
            }
        )
    }

    override fun onModeChanged(newMode: VisionMode, previousMode: VisionMode) {
        currentActiveMode = newMode
        if (_isEnrollmentActive) {
            Log.d(TAG, "onModeChanged ignored for active frame analyzer while face enrollment is in progress.")
            return
        }
        if (isDiagnosticSessionActive) {
            return
        }
        stopFrameStallWatchdog()
        when (newMode) {
            VisionMode.NAVIGATE -> {
                pathAnalyzer.reset("Mode changed to NAVIGATE")
                readCoordinator.deactivate()
                peopleCoordinator.deactivate()
                currencyCoordinator.deactivate()
                if (_state.value is CameraState.Streaming || _state.value is CameraState.Initializing) {
                    yoloAnalyzer.activateSession()
                    setVisionFrameAnalyzer(yoloAnalyzer)
                    yoloAnalyzer.ensureInitializedAsync(
                        executor = analysisExecutor,
                        announceOnReady = (_state.value is CameraState.Streaming)
                    )
                    if (_state.value is CameraState.Streaming && !isDiagnosticSessionActive) {
                        streamingStartedAtUptimeMs = SystemClock.uptimeMillis()
                        startFrameStallWatchdog()
                    }
                } else {
                    yoloAnalyzer.reset()
                    clearFrameAnalyzer()
                }
            }
            VisionMode.PATH_ASSISTANCE -> {
                yoloAnalyzer.reset("Mode changed to PATH_ASSISTANCE")
                readCoordinator.deactivate()
                peopleCoordinator.deactivate()
                currencyCoordinator.deactivate()
                if (_state.value is CameraState.Streaming || _state.value is CameraState.Initializing) {
                    pathAnalyzer.activateSession()
                    setVisionFrameAnalyzer(pathAnalyzer)
                    pathAnalyzer.ensureInitializedAsync(
                        executor = analysisExecutor,
                        announceOnReady = (_state.value is CameraState.Streaming)
                    )
                } else {
                    pathAnalyzer.reset()
                    clearFrameAnalyzer()
                }
            }
            VisionMode.READ -> {
                yoloAnalyzer.reset("Mode changed to READ")
                pathAnalyzer.reset("Mode changed to READ")
                peopleCoordinator.deactivate()
                currencyCoordinator.deactivate()
                readCoordinator.activate()
                setFrameAnalyzer(readCoordinator.frameAnalyzer)
            }
            VisionMode.PEOPLE -> {
                yoloAnalyzer.reset("Mode changed to PEOPLE")
                pathAnalyzer.reset("Mode changed to PEOPLE")
                readCoordinator.deactivate()
                currencyCoordinator.deactivate()
                peopleCoordinator.activate()
                setFrameAnalyzer(peopleCoordinator.frameAnalyzer)
            }
            VisionMode.CURRENCY -> {
                yoloAnalyzer.reset("Mode changed to CURRENCY")
                pathAnalyzer.reset("Mode changed to CURRENCY")
                readCoordinator.deactivate()
                peopleCoordinator.deactivate()
                currencyCoordinator.activate()
                setFrameAnalyzer(currencyCoordinator.frameAnalyzer)
            }
            else -> {
                clearFrameAnalyzer()
                yoloAnalyzer.reset("Mode changed to $newMode")
                pathAnalyzer.reset("Mode changed to $newMode")
                readCoordinator.deactivate()
                peopleCoordinator.deactivate()
                currencyCoordinator.deactivate()
            }
        }

        if (!isEnabledFor(newMode)) {
            Log.d(TAG, "Active mode switched to $newMode (no camera needed). Releasing camera.")
            stopCamera()
        }
    }

    override fun buildDiagnosticReport(): String {
        val usb = usbMonitor.snapshot.value
        val hw = _cameraHardwareSnapshot.value
        val session = _activeSessionInfo.value
        val frameDiag = frameDispatcher.diagnostics.value
        val diagSummary = diagnosticFrameConsumer.summary.value
        val feasibility = _externalFeasibilityState.value
        val yolo = yoloAnalyzer.yoloState.value

        return buildString {
            appendLine("=== VisionEye USB & Camera Feasibility Report ===")
            appendLine("Feasibility state: ${feasibility.summary}")
            appendLine("USB host supported: ${usb.isUsbHostSupported}")
            appendLine("USB manager available: ${usb.usbManagerAvailable}")
            appendLine("Android CAMERA permission: ${usb.hasCameraPermission}")
            appendLine("USB raw deviceList size: ${usb.rawDeviceCount} (inspected=${usb.inspectedDeviceCount})")
            if (usb.enumerationErrorCategory != null || usb.enumerationErrorMessage != null) {
                appendLine("USB enumeration error: [${usb.enumerationErrorCategory}] ${usb.enumerationErrorMessage}")
            }
            appendLine("USB event: ${usb.lastEventSummary ?: "None"}")
            appendLine("USB devices (${usb.devices.size}):")
            if (usb.devices.isEmpty()) {
                appendLine("  (none)")
            } else {
                usb.devices.forEach { dev ->
                    val ifaces = dev.interfaces.joinToString(", ") {
                        "if#${it.id}=${it.classLabel}(sub=${it.interfaceSubclass},proto=${it.interfaceProtocol})"
                    }
                    val devErr = dev.deviceInspectionError?.let { " inspectionErr=[$it]" } ?: ""
                    appendLine(
                        "  - ${dev.productName ?: dev.deviceName} VID=${dev.vendorIdHex} PID=${dev.productIdHex} " +
                            "class=${dev.deviceClassLabel} videoClass=${dev.hasVideoClassInterface} " +
                            "perm=${dev.hasPermission} interfaces=[$ifaces]$devErr"
                    )
                }
            }
            appendLine("Camera2 devices (${hw.camera2Devices.size}):")
            hw.camera2Devices.forEach { c2 ->
                appendLine(
                    "  - id=${c2.cameraId} facing=${c2.lensFacingLabel} external=${c2.isExternal} " +
                        "level=${c2.hardwareLevelLabel} yuv=${c2.yuvOutputSizes.take(4)} fps=${c2.fpsRanges}"
                )
            }
            appendLine("CameraX devices (${hw.cameraXDevices.size}):")
            hw.cameraXDevices.forEach { cx ->
                appendLine(
                    "  - id=${cx.camera2Id ?: "?"} facing=${cx.lensFacingLabel} external=${cx.isExternal} " +
                        "impl=${cx.implementationType} fps=${cx.supportedFpsRanges}"
                )
            }
            if (!hw.inspectionError.isNullOrBlank()) {
                appendLine("Inspection error: ${hw.inspectionError}")
            }
            appendLine("Active session:")
            appendLine("  selectedSource=${session.selectedSource.displayName}")
            appendLine("  activeCameraId=${session.activeCameraId ?: "None"} facing=${session.activeLensFacingLabel}")
            appendLine("  profile=${session.useCaseProfile.displayName} isExternalActive=${session.isExternalActive}")
            appendLine("  disconnected=${session.isDisconnected} error=${session.lastError ?: "None"}")
            appendLine("Metrics (note: YOLO inference is throttled to ~5 FPS):")
            appendLine("  dispatcherSource=${frameDiag.source?.displayName ?: "None"}")
            appendLine("  frameSize=${frameDiag.imageWidth}x${frameDiag.imageHeight}")
            appendLine("  receivedFps=${String.format(Locale.US, "%.1f", frameDiag.receivedFps)} receivedCount=${frameDiag.receivedFrameCount}")
            appendLine("  inferenceFps=${String.format(Locale.US, "%.1f", frameDiag.processedInferenceFps)} analyzedCount=${frameDiag.analyzedFrameCount}")
            appendLine("  droppedOrSkipped=${frameDiag.droppedOrSkippedFrameCount}")
            appendLine("  processingMs=${frameDiag.lastProcessingDurationMs} frameAgeMs=${frameDiag.frameAgeMs?.toString() ?: "Unavailable"}")
            appendLine(
                "  diagnosticConsumerProcessed=${diagSummary.processedCount} " +
                    "format=${diagSummary.lastFormat?.name ?: "None"} " +
                    "bytes=${diagSummary.lastPayloadBytes} error=${diagSummary.lastError ?: "None"}"
            )
            appendLine("YOLO obstacle detection:")
            appendLine("  ready=${yolo.isReady} initState=${yolo.statusCode} initErr=${yolo.initializationError ?: "None"}")
            appendLine("  lastValidFrameMs=${yolo.lastValidFrameTimestampMs} lastInferenceMs=${yolo.lastInferenceTimestamp} stale=${yolo.isFrameStale}")
            appendLine("  inferenceErr=${yolo.currentInferenceError ?: "None"} recoveryAttempts=${yolo.recoveryAttemptCount} exhausted=${yolo.isRecoveryExhausted}")
            appendLine("  activeDetections=${yolo.activeDetectionCount} relevantObstacles=${yolo.relevantObstacles.size} eligibleSpeech=${yolo.eligibleSpeechCandidateCount} suppressedSpeech=${yolo.suppressedAlertCount}")
            val tr = yolo.trackingDiagnostics
            val sc = yolo.spatialConfig
            appendLine(
                "  tracking: active=${tr.activeTrackCount} tentative=${tr.tentativeTrackCount} " +
                    "confirmed=${tr.confirmedTrackCount} missing=${tr.missingTrackCount} expired=${tr.expiredTrackCount} " +
                    "ids=${tr.activeTrackIds} maxAgeMs=${tr.maxTrackAgeMs} maxObsAgeMs=${tr.maxLastObservationAgeMs} " +
                    "assocUs=${tr.associationDurationUs} resetReason=${tr.lastResetReason ?: "None"}"
            )
            val ann = yolo.announcementDiagnostics
            appendLine(
                "  relevance: raw=${tr.rawDetectionCount} confirmed=${tr.confirmedTrackCount} " +
                    "relevant=${tr.relevantObstacleCount} ranked=${tr.rankedCandidateCount} " +
                    "speechEligible=${tr.speechEligibleCount} selected=${tr.selectedAlertCount} suppressed=${tr.suppressedCandidateCount}"
            )
            appendLine(
                "  announcements: session=${ann.sessionId ?: "None"}(gen=${ann.sessionGeneration}) " +
                    "proposed=${ann.latestProposedMessage ?: "None"} accepted=${ann.latestAcceptedMessage ?: "None"} " +
                    "started=${ann.latestStartedMessage ?: "None"} completed=${ann.lastCompletedMessage ?: "None"} " +
                    "ageMs=${ann.lastAnnouncementAgeMs?.toString() ?: "Unavailable"} tracks=${ann.associatedTrackIds} " +
                    "dupSup=${ann.duplicateSuppressionCount} exp=${ann.expiredAnnouncementCount} intr=${ann.interruptedAnnouncementCount} " +
                    "supReason=${ann.latestSuppressionReason ?: "None"} escReason=${ann.priorityEscalationReason ?: "None"}"
            )
            appendLine(
                "  spatialConfig: zones=[${sc.leftZoneBoundary}, ${sc.rightZoneBoundary}] " +
                    "dirHyst=${sc.directionHysteresisMargin} dirPersist=${sc.directionPersistenceObservations} " +
                    "proxAlpha=${sc.proximitySmoothingAlpha} proxHyst=${sc.proximityHysteresisMargin} proxPersist=${sc.proximityPersistenceObservations}"
            )
            val vis = yolo.visibilityDiagnostics
            val acc = _accessibilityDiagnostics.value
            appendLine(
                "  visibility: status=${vis.status} meanLuma=${vis.meanLuma?.let { String.format(Locale.US, "%.1f", it) } ?: "Unavailable"} " +
                    "stdDev=${vis.lumaStdDev?.let { String.format(Locale.US, "%.1f", it) } ?: "Unavailable"} " +
                    "warningActive=${vis.warningActive} sampleCount=${vis.sampleCount} sampleMs=${vis.lastSampleTimestampMs}"
            )
            appendLine(
                "  accessibility: keepScreenOn=${acc.keepScreenOnActive} hapticPref=${acc.hapticPreferenceEnabled} " +
                    "sysHaptic=${acc.systemHapticAvailable} lastHaptic=${acc.latestHapticEvent?.name ?: "None"} " +
                    "accErr=${acc.accessibilityErrorState ?: "None"}"
            )
            val perf = yolo.performanceDiagnostics
            val buf = perf.bufferStats
            if (perf.sampleCount == 0 && perf.failedInferenceCount == 0L) {
                appendLine(
                    "  performance: Collecting samples... " +
                        "(alloc in=${buf.inputBufferAllocations} out=${buf.outputBufferAllocations} bmp=${buf.reusableLetterboxBitmapAllocations}, " +
                        "reuse in=${buf.inputBufferReuses} out=${buf.outputBufferReuses} bmp=${buf.letterboxBitmapReuses})"
                )
            } else {
                fun fmt2(v: Double) = String.format(Locale.US, "%.2f", v)
                fun fmt1(v: Double) = String.format(Locale.US, "%.1f", v)
                appendLine(
                    "  performance: samples=${perf.sampleCount}/${perf.windowCapacity} " +
                        "conv=${fmt2(perf.lastFrameConversionMs)}ms preproc=${fmt2(perf.lastPreprocessingMs)}ms " +
                        "tensor=${fmt2(perf.lastTensorPreparationMs)}ms inf=${fmt2(perf.lastInferenceMs)}ms " +
                        "post=${fmt2(perf.lastPostprocessingMs)}ms track=${fmt2(perf.lastTrackingAndSpatialMs)}ms " +
                        "rank=${fmt2(perf.lastRelevanceAndRankingMs)}ms total=${fmt2(perf.lastTotalAnalysisMs)}ms"
                )
                appendLine(
                    "  perfStats: avgTotal=${fmt2(perf.avgAnalysisMs)}ms maxTotal=${fmt2(perf.maxObservedAnalysisMs)}ms " +
                        "avgInf=${fmt2(perf.avgInferenceMs)}ms medInf=${fmt2(perf.medianInferenceMs)}ms p95Inf=${fmt2(perf.p95InferenceMs)}ms " +
                        "frameAge=${perf.lastFrameAgeMs?.toString() ?: "Unavailable"}ms" +
                        "(avg=${fmt1(perf.avgFrameAgeMs)} p95=${fmt1(perf.p95FrameAgeMs)}, ${perf.lastFrameAgeSourceLabel})"
                )
                appendLine(
                    "  perfRatesAndBuffers: camFps=${fmt1(perf.cameraArrivalFps)} analyzedFps=${fmt1(perf.analyzedFps)} " +
                        "succInfFps=${fmt1(perf.successfulInferenceFps)} analyzed=${perf.analyzedFrameCount} " +
                        "succ=${perf.successfulInferenceCount} fail=${perf.failedInferenceCount} drop=${perf.schedulerDroppedFrameCount} " +
                        "src=${perf.lastSourceWidth}x${perf.lastSourceHeight}@${perf.lastFrameRotationDegrees}deg " +
                        "srcBmp(alloc=${perf.sourceConversionBitmapAllocations},reuse=${perf.sourceConversionBitmapReuses}) " +
                        "rotBmpAlloc=${buf.intermediateRotationBitmapAllocations} " +
                        "alloc(in=${buf.inputBufferAllocations},out=${buf.outputBufferAllocations},bmp=${buf.reusableLetterboxBitmapAllocations},pix=${buf.pixelScratchArrayAllocations}) " +
                        "reuse(in=${buf.inputBufferReuses},out=${buf.outputBufferReuses},bmp=${buf.letterboxBitmapReuses},pix=${buf.pixelScratchArrayReuses}) " +
                        "bufReason=${buf.lastBufferReallocationReason ?: "None"}"
                )
            }
            if (tr.spatialAssessments.isNotEmpty()) {
                tr.spatialAssessments.forEach { sa ->
                    appendLine(
                        "    track#${sa.trackId ?: "?"}: rawDir=${sa.rawDirection} stableDir=${sa.stabilizedDirection} " +
                            "area=${String.format(Locale.US, "%.3f", sa.apparentArea)} overlap=${sa.centerOverlapPercent}% " +
                            "bottom=${String.format(Locale.US, "%.3f", sa.bottomEdge)} prox=${sa.proximity} " +
                            "uncert=${sa.uncertainty} trunc=${sa.isTruncated} obsAgeMs=${sa.lastObservationAgeMs}"
                    )
                }
            }
            if (tr.candidateDiagnostics.isNotEmpty()) {
                tr.candidateDiagnostics.forEach { cand ->
                    appendLine(
                        "    cand#${cand.trackId ?: "?"}: class=${cand.canonicalClassName} cat=${cand.semanticCategory.name} " +
                            "prox=${cand.proximity} overlap=${cand.centerOverlapPercent}% dir=${cand.stabilizedDirection} " +
                            "uncert=${cand.uncertainty} prio=${cand.priority} state=${cand.relevanceState} " +
                            "rank=#${cand.rankingPosition} reason=${cand.reason}"
                    )
                }
            }
        }
    }

    fun release() {
        stopDiagnosticMonitoring()
        stopCamera()
        objectDetector.close()
        pathSegmenter.close()
        readCoordinator.release()
        currencyCoordinator.release()
        peopleCoordinator.release()
        faceDetector.close()
        embeddingModel.close()
        if (!analysisExecutor.isShutdown) {
            analysisExecutor.shutdown()
        }
    }

    companion object {
        private const val TAG = "VisionEyeCameraManager"
        private const val USB_LOG_TAG = "VisionEye_USB"
        private const val FRAME_WATCHDOG_INTERVAL_MS = 2000L
        private const val FRAME_STALL_TIMEOUT_MS = 4000L
    }
}
