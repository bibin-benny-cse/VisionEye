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
import android.view.View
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
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.bibin.visioneye.ai.ExperimentalGpuDetectorSession
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.PerceptionHealthSnapshot
import com.bibin.visioneye.ai.YoloDebugState
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.ai.YoloV8Detector
import com.bibin.visioneye.ai.benchmark.BenchmarkKind
import com.bibin.visioneye.ai.benchmark.BenchmarkUiState
import com.bibin.visioneye.ai.benchmark.DeviceThermalMonitor
import com.bibin.visioneye.ai.benchmark.InferenceBenchmarkCoordinator
import com.bibin.visioneye.ai.benchmark.SchedulerBenchmarkMode
import com.bibin.visioneye.camera.external.CameraHardwareInspector
import com.bibin.visioneye.camera.external.CameraHardwareSnapshot
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.external.CameraUseCaseProfile
import com.bibin.visioneye.camera.external.ExternalCameraFeasibilityState
import com.bibin.visioneye.camera.frame.BoundedPipelineMetrics
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.source.ActiveCameraConsumer
import com.bibin.visioneye.camera.source.CameraSessionCoordinator
import com.bibin.visioneye.camera.source.GlobalCameraPreferencesRepository
import com.bibin.visioneye.camera.source.GlobalCameraSource
import com.bibin.visioneye.camera.source.SharedPreferencesGlobalCameraPreferencesRepository
import com.bibin.visioneye.camera.usb.UsbDiagnosticsMonitor
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.uvc.DirectUvcBridge
import com.bibin.visioneye.camera.uvc.DirectUvcBridgeFactory
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcResolution
import com.bibin.visioneye.camera.uvc.UvcSessionState
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.currency.CurrencyCoordinator
import com.bibin.visioneye.currency.CurrencyState
import com.bibin.visioneye.people.PeopleCoordinator
import com.bibin.visioneye.people.PeopleState
import com.bibin.visioneye.read.ReadCoordinator
import com.bibin.visioneye.read.ReadState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Concrete CameraX + Direct UVC coordinator for the VisionEye camera subsystem.
 *
 * Centralizes single-session ownership across both phone CameraX ([CameraSelector.DEFAULT_BACK_CAMERA])
 * and Direct UVC external webcams ([DirectUvcBridge]), backed by one global camera preference
 * ([GlobalCameraPreferencesRepository]), generation-safe [YoloFrameAnalyzer], and live
 * [PerceptionHealthSnapshot] evaluation.
 */
class CameraManager(
    private val context: Context,
    targetAnalysisFps: Double = 5.0,
    val objectDetector: ObjectDetector = YoloV8Detector(context),
    override val speechController: com.bibin.visioneye.speech.SpeechController? = null,
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisionEye-FrameAnalyzer").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    },
    private val directUvcBridge: DirectUvcBridge = DirectUvcBridgeFactory.create(context.applicationContext),
    private val globalCameraPreferences: GlobalCameraPreferencesRepository =
        SharedPreferencesGlobalCameraPreferencesRepository(context.applicationContext),
    mainScopeDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : CameraController {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val managerScope = CoroutineScope(SupervisorJob() + mainScopeDispatcher)
    private val bindingGeneration = AtomicLong(0L)

    private val _state = MutableStateFlow<CameraState>(CameraState.Idle)
    override val state: StateFlow<CameraState> = _state.asStateFlow()

    val frameScheduler = FrameScheduler(targetFps = targetAnalysisFps)
    val frameDispatcher = FrameAnalysisDispatcher(scheduler = frameScheduler)

    override val diagnostics: StateFlow<FrameAnalysisDiagnostics> = frameDispatcher.diagnostics

    val yoloAnalyzer = YoloFrameAnalyzer(objectDetector, speechController = speechController)
    override val yoloState: StateFlow<YoloDebugState> = yoloAnalyzer.yoloState

    private val thermalMonitor = DeviceThermalMonitor(appContext)
    val benchmarkCoordinator = InferenceBenchmarkCoordinator(
        objectDetector = objectDetector,
        yoloAnalyzer = yoloAnalyzer,
        frameDispatcher = frameDispatcher,
        thermalProvider = thermalMonitor,
        isLiveCameraReady = {
            _state.value is CameraState.Streaming && !_activeSessionInfo.value.isExternalActive
        },
        liveCameraSourceLabelProvider = {
            "Phone Camera (CameraX id=${_activeSessionInfo.value.activeCameraId ?: "default"})"
        },
        gpuSessionFactory = {
            ExperimentalGpuDetectorSession(appContext, objectDetector.config)
        }
    )
    override val benchmarkState: StateFlow<BenchmarkUiState> = benchmarkCoordinator.state

    @Volatile
    private var isDirectUvcSelectedInDiagnostics: Boolean = false

    @Volatile
    private var isDiagnosticUvcDetectionRequested: Boolean = false

    @Volatile
    private var isHealthTickerScheduled: Boolean = false

    private val healthTickerRunnable = object : Runnable {
        override fun run() {
            if (!isHealthTickerScheduled) return
            refreshPerceptionHealth()
            if (isHealthTickerScheduled) {
                mainHandler.postDelayed(this, HEALTH_TICKER_INTERVAL_MS)
            }
        }
    }

    val sessionCoordinator: CameraSessionCoordinator = CameraSessionCoordinator(
        directUvcBridge = directUvcBridge,
        preferences = globalCameraPreferences,
        objectDetector = objectDetector,
        yoloAnalyzer = yoloAnalyzer,
        analysisExecutor = analysisExecutor,
        targetAnalysisFps = targetAnalysisFps,
        speechController = speechController,
        getCameraXState = { _state.value },
        getCameraXFrameDiagnostics = { frameDispatcher.diagnostics.value },
        getUsbSnapshot = { usbMonitor.snapshot.value },
        onBindPhoneCameraX = {
            val owner = currentLifecycleOwner
            if (owner != null) {
                bindCameraInternal(
                    lifecycleOwner = owner,
                    surfaceProvider = currentSurfaceProvider,
                    source = CameraSourceType.PHONE_BACK,
                    externalCameraId = null,
                    profile = CameraUseCaseProfile.FULL_THREE_USE_CASES,
                    isDiagnostic = false,
                    enableObjectDetection = false
                )
            }
        },
        onReleasePhoneCameraX = { targetState ->
            releaseCurrentBindingsOnly()
            _state.value = targetState
        },
        onAttachConsumerAnalyzer = { consumer ->
            attachConsumerAnalyzerInternal(consumer)
        },
        onClearFrameAnalyzers = {
            clearFrameAnalyzer()
            deactivateNonObstacleCoordinators()
        },
        onStartUsbHostMonitoring = { usbMonitor.startMonitoring() },
        onStopUsbHostMonitoring = { usbMonitor.stopMonitoring() },
        onRefreshUsbHostSnapshot = { usbMonitor.refresh() },
        onUpdateHealthTicker = { updateHealthTickerState() }
    )

    override val perceptionHealth: StateFlow<PerceptionHealthSnapshot> =
        sessionCoordinator.perceptionHealth

    override val uvcState: StateFlow<UvcDiagnosticState> = sessionCoordinator.uvcState

    override val globalCameraState: StateFlow<GlobalCameraState> =
        sessionCoordinator.globalCameraState

    override val uvcPipelineMetrics: StateFlow<BoundedPipelineMetrics> =
        sessionCoordinator.uvcPipelineMetrics

    val readCoordinator = ReadCoordinator(speechController = speechController)
    override val readState: StateFlow<ReadState> = readCoordinator.readState

    val currencyCoordinator = CurrencyCoordinator(context, speechController = speechController)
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
        frameDispatcher.activeGenerationProvider = { yoloAnalyzer.currentGeneration() }
        yoloAnalyzer.onEvaluationUpdated = {
            sessionCoordinator.onYoloEvaluationUpdated()
        }
        readCoordinator.captureProvider = { onSuccess, onError ->
            captureImage(onSuccess, onError)
        }
        frameDispatcher.onFirstFrameReceivedListener = {
            mainHandler.post {
                onFirstDiagnosticOrSessionFrameArrived()
            }
        }
        managerScope.launch {
            directUvcBridge.uvcState.collect { uvcSnap ->
                sessionCoordinator.onUvcStateChanged(uvcSnap)
                if (isDiagnosticSessionActive && isDirectUvcSelectedInDiagnostics) {
                    syncDirectUvcDiagnosticState(CameraSourceType.DIRECT_UVC, uvcSnap)
                }
            }
        }
        managerScope.launch {
            usbMonitor.snapshot.collect {
                sessionCoordinator.onUsbSnapshotUpdated()
            }
        }
        sessionCoordinator.refreshStates()
        sessionCoordinator.refreshPerceptionHealth()
    }

    override fun startPersonEnrollment(name: String) {
        _isEnrollmentActive = true
        invalidatePerception(reEnable = false, reason = "Person enrollment active")
        deactivateNonObstacleCoordinators()
        enrollmentCoordinator.startEnrollment(name)
        if (globalCameraPreferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA) {
            setFrameAnalyzer(enrollmentCoordinator.frameAnalyzer)
        } else {
            clearFrameAnalyzer()
        }
        sessionCoordinator.onModeChanged(currentActiveMode, isEnrollmentActive = true)
        Log.d(TAG, "startPersonEnrollment: enrollment session configured (source=${globalCameraPreferences.preferredSource.value}).")
    }

    override fun stopPersonEnrollment() {
        _isEnrollmentActive = false
        enrollmentCoordinator.stopEnrollment()
        sessionCoordinator.onModeChanged(currentActiveMode, isEnrollmentActive = false)
        val restoredConsumer = CameraSessionCoordinator.consumerForMode(currentActiveMode)
        if (restoredConsumer == ActiveCameraConsumer.NONE) {
            clearFrameAnalyzer()
            deactivateNonObstacleCoordinators()
        } else if (globalCameraPreferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA ||
            restoredConsumer.supportsDirectUvc
        ) {
            attachConsumerAnalyzerInternal(restoredConsumer)
        } else {
            clearFrameAnalyzer()
            deactivateNonObstacleCoordinators()
        }
        Log.d(TAG, "stopPersonEnrollment: restored consumer $restoredConsumer for mode $currentActiveMode.")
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
        val consumer = if (_isEnrollmentActive) {
            ActiveCameraConsumer.FACE_ENROLLMENT
        } else {
            CameraSessionCoordinator.consumerForMode(currentActiveMode)
        }
        startCameraSession(
            consumer = consumer,
            lifecycleOwner = lifecycleOwner,
            surfaceProvider = surfaceProvider
        )
    }

    override fun createDirectUvcPreviewView(context: Context): View {
        return directUvcBridge.createPreviewView(context)
    }

    override fun detachDirectUvcPreviewView(view: View) {
        directUvcBridge.detachPreviewView(view)
    }

    override fun toggleGlobalCameraSource(): GlobalCameraSource {
        return sessionCoordinator.toggleGlobalCameraSource()
    }

    override fun startHomeUsbMonitoring() {
        sessionCoordinator.startHomeUsbMonitoring()
    }

    override fun stopHomeUsbMonitoring() {
        sessionCoordinator.stopHomeUsbMonitoring()
    }

    override fun startCameraSession(
        consumer: ActiveCameraConsumer,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: Preview.SurfaceProvider?
    ) {
        currentLifecycleOwner = lifecycleOwner
        if (surfaceProvider != null) {
            currentSurfaceProvider = surfaceProvider
        }
        isDiagnosticSessionActive = false
        diagnosticObjectDetectionRequested = false
        isDiagnosticUvcDetectionRequested = false
        isDirectUvcSelectedInDiagnostics = false
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = false,
            overrideSource = null,
            cameraXDetectionRequested = false,
            uvcDetectionRequested = false
        )
        sessionCoordinator.startConsumer(consumer)
        updateHealthTickerState()
    }

    override fun stopCameraSession() {
        val activeKind = benchmarkCoordinator.state.value.activeKind
        if (benchmarkCoordinator.state.value.isRunning &&
            activeKind != BenchmarkKind.CONTROLLED_DETECTOR &&
            activeKind != BenchmarkKind.AB_TENSOR_PACKING &&
            activeKind != BenchmarkKind.GPU_COMPATIBILITY_CHECK &&
            activeKind != BenchmarkKind.CONTROLLED_CPU_VS_GPU
        ) {
            benchmarkCoordinator.cancelBenchmark("Camera session stopped")
        }
        sessionCoordinator.stopConsumer()
        currentLifecycleOwner = null
        currentSurfaceProvider = null
        updateHealthTickerState()
    }

    override fun pauseAssistance() {
        sessionCoordinator.pauseAssistance()
    }

    override fun resumeAssistance() {
        sessionCoordinator.resumeAssistance()
    }

    override fun retryCamera() {
        sessionCoordinator.retryCamera()
    }

    override fun requestUsbPermission(): Boolean {
        return sessionCoordinator.requestUsbPermission()
    }

    override fun handleAppBackgroundStop() {
        sessionCoordinator.handleAppBackgroundStop()
    }

    override fun handleAppForegroundStart() {
        sessionCoordinator.handleAppForegroundStart()
    }

    override fun selectDiagnosticUvcDevice(deviceName: String) {
        directUvcBridge.selectUvcDevice(deviceName)
    }

    override fun startDiagnosticMonitoring() {
        usbMonitor.startMonitoring()
        directUvcBridge.startMonitoring()
        if (!isCamera2CallbackRegistered) {
            try {
                platformCamera2Manager?.registerAvailabilityCallback(camera2AvailabilityCallback, mainHandler)
                isCamera2CallbackRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to register Camera2 AvailabilityCallback", t)
            }
        }
        refreshCameraDiagnostics()
        updateHealthTickerState()
    }

    override fun stopDiagnosticMonitoring() {
        val preserveActiveSession = sessionCoordinator.activeConsumer != ActiveCameraConsumer.NONE &&
            sessionCoordinator.activeConsumer != ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS
        if (!preserveActiveSession) {
            invalidatePerception(reEnable = false, reason = "Diagnostic monitoring stopped")
        }
        isDirectUvcSelectedInDiagnostics = false
        isDiagnosticUvcDetectionRequested = false
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = false,
            overrideSource = null,
            cameraXDetectionRequested = false,
            uvcDetectionRequested = false
        )
        stopDiagnosticPreview()
        if (!preserveActiveSession) {
            directUvcBridge.setFrameConsumer(null)
            directUvcBridge.stopPreview()
            if (!sessionCoordinator.isHomeMonitoringActive) {
                directUvcBridge.stopMonitoring()
                usbMonitor.stopMonitoring()
            }
        }
        if (isCamera2CallbackRegistered) {
            try {
                platformCamera2Manager?.unregisterAvailabilityCallback(camera2AvailabilityCallback)
            } catch (t: Throwable) {
                Log.w(TAG, "Error unregistering Camera2 AvailabilityCallback", t)
            } finally {
                isCamera2CallbackRegistered = false
            }
        }
        updateHealthTickerState()
        refreshPerceptionHealth()
    }

    override fun refreshDiagnosticUvcDevices() {
        directUvcBridge.refreshDevices()
    }

    override fun requestDiagnosticUsbPermission(): Boolean {
        return directUvcBridge.requestUsbPermission()
    }

    override fun startDiagnosticUvcPreview(requestedResolution: UvcResolution) {
        isDirectUvcSelectedInDiagnostics = true
        isDiagnosticSessionActive = true
        diagnosticSource = CameraSourceType.DIRECT_UVC
        diagnosticObjectDetectionRequested = false
        isDiagnosticUvcDetectionRequested = false
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = true,
            overrideSource = CameraSourceType.DIRECT_UVC,
            cameraXDetectionRequested = false,
            uvcDetectionRequested = false
        )
        invalidatePerception(reEnable = false, reason = "Starting diagnostic Direct UVC preview")
        releaseCurrentBindingsOnly()
        _state.value = CameraState.Idle
        objectDetector.recoverFromTransientError()
        directUvcBridge.startMonitoring()
        directUvcBridge.startPreview(requestedResolution)
        updateHealthTickerState()
        refreshPerceptionHealth()
    }

    override fun selectDiagnosticUvcResolution(resolution: UvcResolution) {
        directUvcBridge.selectResolution(resolution)
    }

    override fun retryDiagnosticUvcConnection() {
        directUvcBridge.retryConnection()
    }

    override fun stopDiagnosticUvcPreview() {
        isDiagnosticUvcDetectionRequested = false
        directUvcBridge.setFrameConsumer(null)
        invalidatePerception(reEnable = false, reason = "Diagnostic UVC preview stopped")
        directUvcBridge.stopPreview()
        updateHealthTickerState()
        refreshPerceptionHealth()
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
        // Enforce single active source: stop Direct UVC before binding any CameraX diagnostic source
        if (source != CameraSourceType.DIRECT_UVC) {
            isDiagnosticUvcDetectionRequested = false
            directUvcBridge.setFrameConsumer(null)
            directUvcBridge.stopPreview()
        }
        isDirectUvcSelectedInDiagnostics = (source == CameraSourceType.DIRECT_UVC)
        val allowDetection = enableObjectDetection && profile != CameraUseCaseProfile.PREVIEW_ONLY
        invalidatePerception(reEnable = allowDetection, reason = "Starting diagnostic preview ($source)")
        releaseCurrentBindingsOnly()
        objectDetector.recoverFromTransientError()

        isDiagnosticSessionActive = true
        diagnosticSource = source
        diagnosticExternalCameraId = externalCameraId
        diagnosticProfile = profile
        diagnosticObjectDetectionRequested = allowDetection
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = true,
            overrideSource = source,
            cameraXDetectionRequested = allowDetection,
            uvcDetectionRequested = false
        )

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
        updateHealthTickerState()
        refreshPerceptionHealth()
    }

    override fun setDiagnosticObjectDetectionEnabled(enabled: Boolean) {
        if (isDirectUvcSelectedInDiagnostics) {
            val uvc = directUvcBridge.uvcState.value
            val canRunUvc = enabled && uvc.sessionState.isLiveVideoActive && uvc.sessionGeneration > 0L
            isDiagnosticUvcDetectionRequested = canRunUvc
            sessionCoordinator.setDiagnosticSessionFlags(
                isDiagnosticActive = true,
                overrideSource = CameraSourceType.DIRECT_UVC,
                cameraXDetectionRequested = false,
                uvcDetectionRequested = canRunUvc
            )
            objectDetector.recoverFromTransientError()
            if (canRunUvc) {
                directUvcBridge.setFrameConsumer { frame -> submitDirectUvcFrame(frame) }
                attachDirectUvcSession(uvc.sessionGeneration, isStreaming = true, isDetectionEnabled = true)
            } else {
                directUvcBridge.setFrameConsumer(null)
                attachDirectUvcSession(uvc.sessionGeneration, isStreaming = false, isDetectionEnabled = false)
            }
            updateHealthTickerState()
            refreshPerceptionHealth()
            return
        }
        if (!isDiagnosticSessionActive) return
        val allowDetection = enabled && diagnosticProfile != CameraUseCaseProfile.PREVIEW_ONLY
        diagnosticObjectDetectionRequested = allowDetection
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = true,
            overrideSource = diagnosticSource,
            cameraXDetectionRequested = allowDetection,
            uvcDetectionRequested = false
        )

        if (!allowDetection) {
            clearFrameAnalyzer()
            invalidatePerception(reEnable = false, reason = "Diagnostic object detection disabled")
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                isDiagnosticObjectDetectionEnabled = false,
                awaitingFreshFrameForDetection = false
            )
            refreshPerceptionHealth()
            return
        }

        // Advance analysis generation on every disable -> re-enable transition inside the same session
        objectDetector.recoverFromTransientError()
        invalidatePerception(reEnable = true, reason = "Diagnostic object detection enabled", disableUvcRunner = false)
        val hasFreshFrames = frameDispatcher.diagnostics.value.receivedFrameCount > 0L
        if (_state.value is CameraState.Streaming && hasFreshFrames) {
            setFrameAnalyzer(yoloAnalyzer)
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                isDiagnosticObjectDetectionEnabled = true,
                awaitingFreshFrameForDetection = false
            )
        } else {
            // Defer attaching YOLO & obstacle speech until at least 1 fresh frame arrives
            clearFrameAnalyzer()
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                isDiagnosticObjectDetectionEnabled = true,
                awaitingFreshFrameForDetection = true
            )
        }
        refreshPerceptionHealth()
    }

    override fun stopDiagnosticPreview() {
        val activeKind = benchmarkCoordinator.state.value.activeKind
        if (benchmarkCoordinator.state.value.isRunning &&
            activeKind != BenchmarkKind.CONTROLLED_DETECTOR &&
            activeKind != BenchmarkKind.AB_TENSOR_PACKING &&
            activeKind != BenchmarkKind.GPU_COMPATIBILITY_CHECK &&
            activeKind != BenchmarkKind.CONTROLLED_CPU_VS_GPU
        ) {
            benchmarkCoordinator.cancelBenchmark("Diagnostic preview stopped")
        }
        val preserveUvcSource = isDirectUvcSelectedInDiagnostics && directUvcBridge.uvcState.value.sessionState.isConnectingOrActive
        if (!preserveUvcSource) {
            invalidatePerception(reEnable = false, reason = "Diagnostic preview stopped")
        } else {
            // Stopping CameraX only while Direct UVC remains active: leave UVC session untouched
            releaseCurrentBindingsOnly()
        }
        val wasDiagnostic = isDiagnosticSessionActive
        isDiagnosticSessionActive = false
        diagnosticObjectDetectionRequested = false
        diagnosticSource = if (preserveUvcSource) CameraSourceType.DIRECT_UVC else CameraSourceType.PHONE_BACK
        diagnosticExternalCameraId = null
        diagnosticProfile = CameraUseCaseProfile.FULL_THREE_USE_CASES
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = preserveUvcSource,
            overrideSource = if (preserveUvcSource) CameraSourceType.DIRECT_UVC else null,
            cameraXDetectionRequested = false,
            uvcDetectionRequested = isDiagnosticUvcDetectionRequested
        )
        if (wasDiagnostic) {
            if (preserveUvcSource) {
                camera = null
                currentLifecycleOwner = null
                if (_state.value is CameraState.Streaming || _state.value is CameraState.Initializing) {
                    _state.value = CameraState.Idle
                }
            } else {
                stopCamera()
                _activeSessionInfo.value = ActiveCameraSessionInfo()
            }
            recomputeFeasibility()
        }
        refreshPerceptionHealth()
    }

    private fun onFirstDiagnosticOrSessionFrameArrived() {
        val currentSession = _activeSessionInfo.value
        if (isDiagnosticSessionActive &&
            diagnosticObjectDetectionRequested &&
            diagnosticProfile != CameraUseCaseProfile.PREVIEW_ONLY &&
            _state.value is CameraState.Streaming
        ) {
            setFrameAnalyzer(yoloAnalyzer)
            if (currentSession.awaitingFreshFrameForDetection) {
                _activeSessionInfo.value = currentSession.copy(
                    awaitingFreshFrameForDetection = false
                )
            }
        }
        recomputeFeasibility()
        refreshPerceptionHealth()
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
            recomputeFeasibility()
            return
        }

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
                    yoloAnalyzer.invalidateGeneration(
                        reEnable = enableObjectDetection && profile != CameraUseCaseProfile.PREVIEW_ONLY,
                        reason = "Diagnostic CameraX session bound"
                    )
                    if (!enableObjectDetection) {
                        readCoordinator.deactivate()
                        currencyCoordinator.deactivate()
                        peopleCoordinator.deactivate()
                    }
                } else {
                    val consumer = if (sessionCoordinator.activeConsumer != ActiveCameraConsumer.NONE &&
                        sessionCoordinator.activeConsumer != ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS
                    ) {
                        sessionCoordinator.activeConsumer
                    } else if (_isEnrollmentActive) {
                        ActiveCameraConsumer.FACE_ENROLLMENT
                    } else {
                        CameraSessionCoordinator.consumerForMode(currentActiveMode)
                    }
                    attachConsumerAnalyzerInternal(consumer)
                    if (consumer == ActiveCameraConsumer.OBSTACLE_DETECTION) {
                        speechController?.announceMode(VisionMode.NAVIGATE)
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
                attachCameraXStateObserver(
                    boundCamera = boundCamera,
                    lifecycleOwner = lifecycleOwner,
                    generation = generation,
                    cameraId = actualId,
                    isExternal = isActualExternal
                )
                _state.value = CameraState.Streaming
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
                refreshPerceptionHealth()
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
        camera = null
        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null
        imageCapture = null
        clearFrameAnalyzer()
        yoloAnalyzer.invalidateGeneration(reEnable = false, reason = errorMsg)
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
        refreshPerceptionHealth()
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
            val err = camState.error ?: return@Observer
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
            }
        }
        observedCameraStateLiveData = liveData
        observedCameraStateObserver = observer
        liveData.observe(lifecycleOwner, observer)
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
            val cameraMissing = try {
                platformCamera2Manager?.cameraIdList?.contains(activeExtId) == false
            } catch (_: Throwable) {
                false
            }
            val detached = cameraMissing ||
                (usbSnapshot.lastEventSummary?.startsWith("USB detached:") == true && !usbSnapshot.hasVideoClassDevice)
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
        val msg = "External USB webcam disconnected (cameraId=$cameraId)"
        releaseCurrentBindingsOnly()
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
        invalidatePerception(reEnable = false, reason = msg)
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
        bindingGeneration.incrementAndGet()
        detachCameraXStateObserver()
        clearFrameAnalyzer()
        yoloAnalyzer.invalidateGeneration(reEnable = false, reason = "Camera bindings released")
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
            if (!isDirectUvcSelectedInDiagnostics) {
                _activeSessionInfo.value = _activeSessionInfo.value.copy(
                    activeCameraId = null,
                    activeLensFacingLabel = "None",
                    isExternalActive = false,
                    awaitingFreshFrameForDetection = false
                )
            }
            recomputeFeasibility()
            refreshPerceptionHealth()
            Log.d(TAG, "Camera unbind and analyzer release complete.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unbind camera", e)
            _state.value = CameraState.Error(
                message = "Failed to unbind camera: ${e.localizedMessage}",
                cause = e
            )
            refreshPerceptionHealth()
        }
    }

    override fun startCamera() {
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

    override fun pauseCamera() {
        try {
            directUvcBridge.setFrameConsumer(null)
            directUvcBridge.stopPreview()
            releaseCurrentBindingsOnly()
            _state.value = CameraState.Paused
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                activeCameraId = null,
                isExternalActive = false
            )
            invalidatePerception(reEnable = false, reason = "Camera paused")
            updateHealthTickerState()
            sessionCoordinator.refreshStates()
            Log.d(TAG, "Camera paused.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to pause camera", e)
        }
    }

    override fun stopCamera() {
        directUvcBridge.setFrameConsumer(null)
        directUvcBridge.stopPreview()
        unbindCamera()
        currentLifecycleOwner = null
        _state.value = CameraState.Idle
        invalidatePerception(reEnable = false, reason = "Camera stopped")
        updateHealthTickerState()
        sessionCoordinator.refreshStates()
    }

    override fun setFrameAnalyzer(analyzer: FrameAnalyzer) {
        frameDispatcher.clearAnalyzers()
        frameDispatcher.addAnalyzer(analyzer)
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

    override fun attachDirectUvcSession(
        sessionId: Long,
        isStreaming: Boolean,
        isDetectionEnabled: Boolean
    ) {
        val active = isStreaming && isDetectionEnabled && sessionId > 0L
        if (active && (camera != null || _state.value is CameraState.Streaming || _state.value is CameraState.Initializing)) {
            releaseCurrentBindingsOnly()
        }
        sessionCoordinator.attachDirectUvcSession(
            sessionId = sessionId,
            isStreaming = isStreaming,
            isDetectionEnabled = isDetectionEnabled
        )
    }

    override fun syncDirectUvcDiagnosticState(
        selectedSource: CameraSourceType,
        uvcState: UvcDiagnosticState
    ) {
        val selectingUvc = selectedSource == CameraSourceType.DIRECT_UVC
        isDirectUvcSelectedInDiagnostics = selectingUvc
        sessionCoordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = isDiagnosticSessionActive,
            overrideSource = if (selectingUvc) CameraSourceType.DIRECT_UVC else selectedSource,
            cameraXDetectionRequested = diagnosticObjectDetectionRequested,
            uvcDetectionRequested = isDiagnosticUvcDetectionRequested
        )
        if (selectingUvc) {
            diagnosticSource = CameraSourceType.DIRECT_UVC
            val metrics = sessionCoordinator.uvcPipelineMetrics.value
            _activeSessionInfo.value = ActiveCameraSessionInfo(
                selectedSource = CameraSourceType.DIRECT_UVC,
                requestedCameraId = uvcState.activeDevice?.identityKey,
                activeCameraId = if (uvcState.sessionState.isConnectingOrActive || uvcState.activeDevice != null) {
                    uvcState.activeDevice?.let { "${it.deviceName} (${it.vendorIdHex}:${it.productIdHex})" }
                } else {
                    null
                },
                activeLensFacingLabel = "Direct UVC (${uvcState.sessionState.label})",
                useCaseProfile = diagnosticProfile,
                isExternalActive = uvcState.sessionState.isLiveVideoActive,
                isDisconnected = uvcState.sessionState == UvcSessionState.DISCONNECTED,
                isDiagnosticObjectDetectionEnabled = metrics.isEnabled,
                awaitingFreshFrameForDetection = metrics.isEnabled &&
                    uvcState.sessionState == UvcSessionState.WAITING_FOR_FIRST_FRAME,
                lastError = uvcState.lastError
            )
        } else if (_activeSessionInfo.value.selectedSource == CameraSourceType.DIRECT_UVC) {
            _activeSessionInfo.value = _activeSessionInfo.value.copy(
                selectedSource = selectedSource
            )
        }
        refreshPerceptionHealth()
    }

    override fun submitDirectUvcFrame(frame: CameraFrame) {
        sessionCoordinator.submitDirectUvcFrame(frame)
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
        sessionCoordinator.onModeChanged(newMode, _isEnrollmentActive)
        if (_isEnrollmentActive) {
            Log.d(TAG, "onModeChanged ignored for active frame analyzer while face enrollment is in progress.")
            return
        }
        if (isDiagnosticSessionActive) {
            return
        }
        val nextConsumer = CameraSessionCoordinator.consumerForMode(newMode)
        val isSupported = globalCameraPreferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA ||
            nextConsumer == ActiveCameraConsumer.NONE ||
            nextConsumer.supportsDirectUvc
        if (!isSupported) {
            clearFrameAnalyzer()
            deactivateNonObstacleCoordinators()
            if (isEnabledFor(newMode)) {
                refreshPerceptionHealth()
            } else {
                stopCamera()
            }
            return
        }

        if (nextConsumer != ActiveCameraConsumer.NONE &&
            globalCameraPreferences.preferredSource.value == GlobalCameraSource.PHONE_CAMERA
        ) {
            if (!sessionCoordinator.isPausedByUser) {
                attachConsumerAnalyzerInternal(nextConsumer)
                if (nextConsumer == ActiveCameraConsumer.OBSTACLE_DETECTION && _state.value is CameraState.Streaming) {
                    speechController?.announceMode(VisionMode.NAVIGATE)
                }
            }
        } else if (nextConsumer == ActiveCameraConsumer.NONE) {
            clearFrameAnalyzer()
            deactivateNonObstacleCoordinators()
        }

        if (!isEnabledFor(newMode)) {
            Log.d(TAG, "Active mode switched to $newMode (no camera needed). Releasing camera.")
            stopCamera()
        } else {
            refreshPerceptionHealth()
        }
    }

    private fun attachConsumerAnalyzerInternal(consumer: ActiveCameraConsumer) {
        when (consumer) {
            ActiveCameraConsumer.OBSTACLE_DETECTION -> {
                deactivateNonObstacleCoordinators()
                yoloAnalyzer.invalidateGeneration(reEnable = true, reason = "Obstacle detection analyzer attached")
                setFrameAnalyzer(yoloAnalyzer)
            }
            ActiveCameraConsumer.READ_TEXT -> {
                peopleCoordinator.deactivate()
                currencyCoordinator.deactivate()
                yoloAnalyzer.invalidateGeneration(reEnable = false, reason = "Read Text analyzer attached")
                readCoordinator.activate()
                setFrameAnalyzer(readCoordinator.frameAnalyzer)
            }
            ActiveCameraConsumer.PEOPLE_RECOGNITION -> {
                readCoordinator.deactivate()
                currencyCoordinator.deactivate()
                yoloAnalyzer.invalidateGeneration(reEnable = false, reason = "People Recognition analyzer attached")
                peopleCoordinator.activate()
                setFrameAnalyzer(peopleCoordinator.frameAnalyzer)
            }
            ActiveCameraConsumer.CURRENCY_RECOGNITION -> {
                readCoordinator.deactivate()
                peopleCoordinator.deactivate()
                yoloAnalyzer.invalidateGeneration(reEnable = false, reason = "Currency Recognition analyzer attached")
                currencyCoordinator.activate()
                setFrameAnalyzer(currencyCoordinator.frameAnalyzer)
            }
            ActiveCameraConsumer.FACE_ENROLLMENT -> {
                deactivateNonObstacleCoordinators()
                yoloAnalyzer.invalidateGeneration(reEnable = false, reason = "Face enrollment analyzer attached")
                setFrameAnalyzer(enrollmentCoordinator.frameAnalyzer)
            }
            ActiveCameraConsumer.NONE,
            ActiveCameraConsumer.DEVELOPER_DIAGNOSTICS -> {
                clearFrameAnalyzer()
                deactivateNonObstacleCoordinators()
            }
        }
    }

    private fun deactivateNonObstacleCoordinators() {
        readCoordinator.deactivate()
        peopleCoordinator.deactivate()
        currencyCoordinator.deactivate()
    }

    private fun updateHealthTickerState() {
        val shouldRun = sessionCoordinator.isHealthTickerNeeded || isDiagnosticSessionActive
        if (shouldRun && !isHealthTickerScheduled) {
            isHealthTickerScheduled = true
            mainHandler.removeCallbacks(healthTickerRunnable)
            mainHandler.postDelayed(healthTickerRunnable, HEALTH_TICKER_INTERVAL_MS)
        } else if (!shouldRun && isHealthTickerScheduled) {
            isHealthTickerScheduled = false
            mainHandler.removeCallbacks(healthTickerRunnable)
        }
    }

    private fun invalidatePerception(
        reEnable: Boolean,
        reason: String?,
        disableUvcRunner: Boolean = true
    ) {
        sessionCoordinator.invalidateMobilityPerception(
            reEnable = reEnable,
            reason = reason,
            disableUvcRunner = disableUvcRunner
        )
    }

    override fun refreshPerceptionHealth() {
        sessionCoordinator.refreshPerceptionHealth()
    }

    override fun buildDiagnosticReport(): String {
        refreshPerceptionHealth()
        val usb = usbMonitor.snapshot.value
        val hw = _cameraHardwareSnapshot.value
        val session = _activeSessionInfo.value
        val frameDiag = frameDispatcher.diagnostics.value
        val feasibility = _externalFeasibilityState.value
        val uvc = directUvcBridge.uvcState.value
        val uvcMetrics = sessionCoordinator.uvcPipelineMetrics.value
        val globalState = globalCameraState.value
        val yolo = yoloAnalyzer.yoloState.value
        val health = perceptionHealth.value
        val isUvcActiveSource = isDirectUvcSelectedInDiagnostics ||
            session.selectedSource == CameraSourceType.DIRECT_UVC ||
            (!isDiagnosticSessionActive &&
                globalState.activeConsumer.supportsDirectUvc &&
                globalCameraPreferences.preferredSource.value == GlobalCameraSource.USB_WEBCAM)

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
            appendLine("Global camera state:")
            appendLine("  globalSelectedSource=${globalState.selectedSource.displayLabel} activeConsumer=${globalState.activeConsumer.displayLabel} lifecycle=${globalState.lifecycleState}")
            appendLine("  activeSource=${globalState.activeSource?.displayLabel ?: "None"} diagnosticOverride=${globalState.diagnosticOverrideSource?.displayName ?: "None"}")
            appendLine("Active session:")
            appendLine("  selectedSource=${session.selectedSource.displayName}")
            if (isUvcActiveSource) {
                val devNode = uvc.activeDevice?.let { "${it.displayName} (${it.deviceName})" } ?: "None"
                appendLine("  backend=Direct UVC (CameraX inactive)")
                appendLine("  uvcDevice=$devNode uvcSessionState=${uvc.sessionState.label} gen=${uvc.sessionGeneration}")
                appendLine("  negotiatedResolution=${uvc.negotiatedResolutionLabel} requestedResolution=${uvc.requestedResolutionLabel}")
                appendLine("  disconnected=${uvc.sessionState == UvcSessionState.DISCONNECTED} error=${uvc.lastError ?: "None"}")
            } else {
                appendLine("  backend=CameraX (Direct UVC inactive)")
                appendLine("  activeCameraId=${session.activeCameraId ?: "None"} facing=${session.activeLensFacingLabel}")
                appendLine("  profile=${session.useCaseProfile.displayName} isExternalActive=${session.isExternalActive}")
                appendLine("  disconnected=${session.isDisconnected} error=${session.lastError ?: "None"}")
            }
            appendLine("Mobility perception & health:")
            appendLine(
                "  health=${health.state.label} reason=\"${health.reason}\" " +
                    "analysisGen=${yolo.analysisGeneration} consecutiveErrors=${yolo.consecutiveErrors}"
            )
            appendLine("  yoloStatus=${yolo.statusMessage} detections=${yolo.detections.size} " +
                "lastInferenceMs=${yolo.inferenceTimeMs}")
            val decDiag = yolo.decisionDiagnostics
            appendLine(
                "  tracksActive=${decDiag.activeTrackCount} relevantObstacles=${decDiag.relevantObstacleCount} " +
                    "selectedHazard=${decDiag.selectedHazardSummary ?: "None"}"
            )
            appendLine(
                "  proximity=${decDiag.selectedProximity.name} roiOverlap=${String.format(Locale.US, "%.2f", decDiag.selectedCentralOverlap)} " +
                    "trend=${decDiag.selectedScaleTrend.name} expiredTracks=${decDiag.expiredTrackIds} " +
                    "suppressed=${decDiag.suppressionReasons}"
            )
            if (isUvcActiveSource) {
                val frame = uvc.frameMetadata
                appendLine("Direct UVC & YOLO pipeline metrics (YOLO throttled to ~5 FPS):")
                appendLine("  frameSize=${frame.width}x${frame.height} format=${frame.decodedPixelFormat} bytes=${frame.byteCount}")
                appendLine("  receivedFps=${String.format(Locale.US, "%.1f", frame.receivedFps)} validFrames=${frame.validFrameCount} invalidFrames=${frame.invalidFrameCount}")
                appendLine("  admittedFps=${String.format(Locale.US, "%.1f", uvcMetrics.admittedAnalysisFps)} completedInferenceFps=${String.format(Locale.US, "%.1f", uvcMetrics.completedInferenceFps)}")
                appendLine("  analyzedFrames=${uvcMetrics.completedInferenceCount} droppedOrSkipped=${uvcMetrics.droppedOrSkippedCount}")
                appendLine(
                    "  conversionMs=${uvcMetrics.lastConversionDurationMs} inferenceMs=${uvcMetrics.lastInferenceDurationMs} " +
                        "totalProcessingMs=${uvcMetrics.lastTotalProcessingDurationMs} " +
                        "arrivalToCompletionMs=${uvcMetrics.lastProcessedFrameAgeMs?.toString() ?: "Unavailable"}"
                )
            } else {
                appendLine("CameraX pipeline metrics (note: YOLO inference is throttled to ~5 FPS):")
                appendLine("  frameSize=${frameDiag.imageWidth}x${frameDiag.imageHeight}")
                appendLine("  receivedFps=${String.format(Locale.US, "%.1f", frameDiag.receivedFps)} receivedCount=${frameDiag.receivedFrameCount}")
                appendLine("  inferenceFps=${String.format(Locale.US, "%.1f", frameDiag.processedInferenceFps)} analyzedCount=${frameDiag.analyzedFrameCount}")
                appendLine("  droppedOrSkipped=${frameDiag.droppedOrSkippedFrameCount}")
                appendLine("  processingMs=${frameDiag.lastProcessingDurationMs} frameAgeMs=${frameDiag.frameAgeMs?.toString() ?: "Unavailable"}")
            }
            appendLine()
            append(directUvcBridge.formatDiagnosticReportSection(uvcMetrics))
        }
    }

    override fun refreshBenchmarkTelemetry() {
        benchmarkCoordinator.refreshMetadataAndTelemetry()
    }

    override fun toggleBenchmarkThreadOption(threadCount: Int) {
        benchmarkCoordinator.toggleCandidateThread(threadCount)
    }

    override fun setBenchmarkLiveThreadCount(threadCount: Int) {
        benchmarkCoordinator.setLiveThreadCount(threadCount)
    }

    override fun setBenchmarkLiveComparisonRepeats(repeats: Int) {
        benchmarkCoordinator.setLiveComparisonRepeats(repeats)
    }

    override fun setBenchmarkSchedulerMode(mode: SchedulerBenchmarkMode) {
        benchmarkCoordinator.setSchedulerMode(mode)
    }

    override fun setBenchmarkSustainedDurationSeconds(seconds: Int) {
        benchmarkCoordinator.setSustainedDurationSeconds(seconds)
    }

    override fun startControlledBenchmark(warmupIterations: Int, measuredIterations: Int): Boolean {
        return benchmarkCoordinator.startControlledBenchmark(
            warmupIterations = warmupIterations,
            measuredIterations = measuredIterations
        )
    }

    override fun startAbTensorBenchmark(warmupIterations: Int, measuredIterations: Int): Boolean {
        return benchmarkCoordinator.startAbTensorBenchmark(
            warmupIterations = warmupIterations,
            measuredIterations = measuredIterations
        )
    }

    override fun startSameFrameCameraAbComparison(): Boolean {
        return benchmarkCoordinator.startSameFrameCameraAbComparison()
    }

    override fun startLiveCameraBenchmark(warmupSeconds: Int, measuredSeconds: Int): Boolean {
        return benchmarkCoordinator.startLiveBenchmark(
            warmupSeconds = warmupSeconds,
            measuredSeconds = measuredSeconds
        )
    }

    override fun startLiveThreadComparisonBenchmark(warmupSeconds: Int, measuredSeconds: Int): Boolean {
        return benchmarkCoordinator.startLiveThreadComparisonBenchmark(
            warmupSeconds = warmupSeconds,
            measuredSeconds = measuredSeconds
        )
    }

    override fun startSustainedThermalBenchmark(warmupSeconds: Int, measuredSeconds: Int?): Boolean {
        return benchmarkCoordinator.startSustainedThermalBenchmark(
            warmupSeconds = warmupSeconds,
            measuredSeconds = measuredSeconds
        )
    }

    override fun setBackendComparisonRepeats(repeats: Int) {
        benchmarkCoordinator.setBackendComparisonRepeats(repeats)
    }

    override fun checkGpuCompatibility(): Boolean {
        return benchmarkCoordinator.checkGpuCompatibility()
    }

    override fun startControlledBackendComparison(warmupIterations: Int, measuredIterations: Int): Boolean {
        return benchmarkCoordinator.startControlledBackendComparison(
            warmupIterations = warmupIterations,
            measuredIterations = measuredIterations
        )
    }

    override fun startSameFrameBackendVerification(): Boolean {
        return benchmarkCoordinator.startSameFrameBackendVerification()
    }

    override fun startLiveBackendComparison(warmupSeconds: Int, measuredSeconds: Int): Boolean {
        return benchmarkCoordinator.startLiveBackendComparison(
            warmupSeconds = warmupSeconds,
            measuredSeconds = measuredSeconds
        )
    }

    override fun startSustainedGpuBenchmark(warmupSeconds: Int, measuredSeconds: Int?): Boolean {
        return benchmarkCoordinator.startSustainedGpuBenchmark(
            warmupSeconds = warmupSeconds,
            measuredSeconds = measuredSeconds
        )
    }

    override fun cancelBenchmark() {
        benchmarkCoordinator.cancelBenchmark("Cancelled by user")
    }

    override fun buildBenchmarkReport(): String {
        return benchmarkCoordinator.buildStructuredReport()
    }

    fun release() {
        isHealthTickerScheduled = false
        mainHandler.removeCallbacks(healthTickerRunnable)
        benchmarkCoordinator.shutdown()
        invalidatePerception(reEnable = false, reason = "CameraManager released")
        sessionCoordinator.release()
        stopDiagnosticMonitoring()
        stopCameraSession()
        directUvcBridge.stopMonitoring()
        managerScope.cancel()
        objectDetector.close()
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
        private const val HEALTH_TICKER_INTERVAL_MS = 500L
    }
}
