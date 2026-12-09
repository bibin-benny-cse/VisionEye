package com.bibin.visioneye.camera

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.view.View
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorConfig
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.PerceptionHealthConfig
import com.bibin.visioneye.ai.PerceptionHealthState
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraFrameMetadata
import com.bibin.visioneye.camera.frame.CameraFramePixelFormat
import com.bibin.visioneye.camera.frame.CameraFrameSource
import com.bibin.visioneye.camera.frame.FrameBufferOwnership
import com.bibin.visioneye.camera.source.InMemoryMobilityCameraPreferencesRepository
import com.bibin.visioneye.camera.source.MobilityCameraSourcePreference
import com.bibin.visioneye.camera.source.MobilitySessionCoordinator
import com.bibin.visioneye.camera.source.SharedPreferencesMobilityCameraPreferencesRepository
import com.bibin.visioneye.camera.usb.UsbDeviceDiagnostic
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import com.bibin.visioneye.camera.usb.UsbInterfaceDiagnostic
import com.bibin.visioneye.camera.uvc.DirectUvcBridge
import com.bibin.visioneye.camera.uvc.UvcDiagnosticState
import com.bibin.visioneye.camera.uvc.UvcFrameMetadata
import com.bibin.visioneye.camera.uvc.UvcResolution
import com.bibin.visioneye.camera.uvc.UvcSessionState
import com.bibin.visioneye.camera.uvc.UvcUsbDeviceIdentity
import com.bibin.visioneye.core.mode.VisionMode
import com.bibin.visioneye.fusion.decision.DecisionConfig
import com.bibin.visioneye.fusion.decision.DefaultDecisionEngine
import com.bibin.visioneye.speech.SpeechController
import com.bibin.visioneye.speech.SpeechEvent
import com.bibin.visioneye.speech.SpeechPriority
import com.bibin.visioneye.speech.SpeechSource
import com.bibin.visioneye.speech.SpeechSubmissionResult
import com.bibin.visioneye.speech.SpeechSubmissionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

/**
 * Deterministic JVM integration and regression tests for M1.2 Production External Webcam Integration.
 *
 * Tests [MobilitySessionCoordinator], [SharedPreferencesMobilityCameraPreferencesRepository],
 * [YoloFrameAnalyzer], and speech isolation without sleeps, ADB, or physical hardware.
 */
class MobilityCameraIntegrationTest {

    private class DirectExecutor : Executor {
        override fun execute(command: Runnable) {
            command.run()
        }
    }

    private class FakeDirectUvcBridge : DirectUvcBridge {
        private val _uvcState = MutableStateFlow(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.IDLE,
                statusMessage = "Idle"
            )
        )
        override val uvcState: StateFlow<UvcDiagnosticState> = _uvcState.asStateFlow()

        var startMonitoringCalls = 0
        var stopMonitoringCalls = 0
        var startPreviewCalls = 0
        var stopPreviewCalls = 0
        var retryCalls = 0
        var requestPermissionCalls = 0
        var selectedResolutionRequested: UvcResolution? = null
        var frameConsumer: ((CameraFrame) -> Unit)? = null
            private set

        val eventsLog = mutableListOf<String>()
        var onStateChangeHook: ((UvcDiagnosticState) -> Unit)? = null

        override fun createPreviewView(context: Context): View = View(context)
        override fun startMonitoring() {
            startMonitoringCalls++
            eventsLog.add("uvc:startMonitoring")
        }

        override fun stopMonitoring() {
            stopMonitoringCalls++
            eventsLog.add("uvc:stopMonitoring")
        }

        override fun refreshDevices() {
            eventsLog.add("uvc:refreshDevices")
        }

        override fun requestUsbPermission(): Boolean {
            requestPermissionCalls++
            eventsLog.add("uvc:requestPermission")
            return true
        }

        override fun startPreview(requestedResolution: UvcResolution) {
            startPreviewCalls++
            selectedResolutionRequested = requestedResolution
            eventsLog.add("uvc:startPreview(${requestedResolution.sizeKey})")
        }

        override fun selectResolution(resolution: UvcResolution) {
            selectedResolutionRequested = resolution
            eventsLog.add("uvc:selectResolution(${resolution.sizeKey})")
        }

        override fun retryConnection() {
            retryCalls++
            eventsLog.add("uvc:retryConnection")
        }

        override fun stopPreview() {
            stopPreviewCalls++
            eventsLog.add("uvc:stopPreview")
        }

        override fun setFrameConsumer(consumer: ((CameraFrame) -> Unit)?) {
            frameConsumer = consumer
            eventsLog.add(if (consumer != null) "uvc:setConsumer" else "uvc:clearConsumer")
        }

        fun emitState(state: UvcDiagnosticState) {
            _uvcState.value = state
            onStateChangeHook?.invoke(state)
        }
    }

    private class FakeDetector : ObjectDetector {
        private val _state = MutableStateFlow<DetectorState>(DetectorState.Ready)
        override val state: StateFlow<DetectorState> = _state.asStateFlow()
        override val config = DetectorConfig()
        override val labels = listOf("person")

        var nextDetections: List<Detection> = emptyList()
        var throwTransientErrorNext = false
        var recoverCalls = 0

        override fun initialize(): Boolean = true

        override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> {
            if (throwTransientErrorNext) {
                throwTransientErrorNext = false
                _state.value = DetectorState.InferenceError("Transient UVC error")
                return emptyList()
            }
            return nextDetections
        }

        override fun recoverFromTransientError() {
            recoverCalls++
            if (_state.value is DetectorState.InferenceError) {
                _state.value = DetectorState.Ready
            }
        }

        override fun close() {}
    }

    private class RecordingSpeechController : SpeechController {
        val events = mutableListOf<SpeechEvent>()
        val stoppedSources = mutableListOf<Pair<SpeechSource, String?>>()
        var activeSosAlive = false

        override fun submit(event: SpeechEvent): SpeechSubmissionResult {
            events.add(event)
            if (event.source == SpeechSource.SOS) {
                activeSosAlive = true
            }
            return SpeechSubmissionResult(event.id, SpeechSubmissionStatus.SPOKEN_IMMEDIATELY)
        }

        override fun speak(utterance: String, priority: SpeechPriority) {
            events.add(SpeechEvent(message = utterance, priority = priority))
        }

        override fun stop() {
            activeSosAlive = false
        }

        override fun stopForSource(source: SpeechSource) {
            stoppedSources.add(source to null)
            if (source == SpeechSource.SOS) activeSosAlive = false
        }

        override fun stopForSourceExcludingSession(source: SpeechSource, preservedSessionId: String?) {
            stoppedSources.add(source to preservedSessionId)
            if (source == SpeechSource.SOS) activeSosAlive = false
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = mutableMapOf<String, Any?>()

        inner class EditorImpl : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { pending[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private fun testBitmap(): Bitmap {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(Bitmap::class.java) as Bitmap
    }

    private fun fakeFrame(
        source: CameraFrameSource,
        sessionId: Long,
        arrivalElapsedMs: Long
    ): CameraFrame {
        val bmp = testBitmap()
        return object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = source,
                sessionId = sessionId,
                width = 640,
                height = 480,
                pixelFormat = if (source == CameraFrameSource.DIRECT_UVC) {
                    CameraFramePixelFormat.NV21
                } else {
                    CameraFramePixelFormat.YUV_420_888
                },
                rotationDegrees = 0,
                isMirrored = false,
                arrivalElapsedMs = arrivalElapsedMs,
                sensorTimestampNs = null,
                ownership = FrameBufferOwnership.OWNED_PER_FRAME_COPY
            )
            override var isReleased: Boolean = false
            override fun toBitmap(): Bitmap = bmp
            override fun release() { isReleased = true }
        }
    }

    private fun webcamIdentity(
        node: String = "/dev/bus/usb/001/002",
        name: String = "USB Composite Device"
    ) = UvcUsbDeviceIdentity(
        deviceName = node,
        productName = name,
        vendorId = 0x4C4A,
        productId = 0x4A55,
        hasVideoClassInterface = true,
        hasAudioClassInterface = true
    )

    private fun buildHarness(
        initialPref: MobilityCameraSourcePreference = MobilityCameraSourcePreference.PHONE_CAMERA
    ): Harness {
        val prefs = InMemoryMobilityCameraPreferencesRepository(initialSource = initialPref)
        val bridge = FakeDirectUvcBridge()
        val detector = FakeDetector()
        val speech = RecordingSpeechController()
        var nowElapsedMs = 10_000L
        val analyzer = YoloFrameAnalyzer(
            detector = detector,
            decisionEngine = DefaultDecisionEngine(
                config = DecisionConfig(minFramesBeforeAlert = 1, cooldownPeriodMs = 3_000L)
            ),
            speechController = speech,
            elapsedTimeProvider = { nowElapsedMs },
            wallTimeProvider = { 1_700_000_000_000L + nowElapsedMs }
        )

        var camXState: CameraState = CameraState.Idle
        val frameDiag = FrameAnalysisDiagnostics()
        var usbSnap = UsbHostDiagnosticSnapshot(isUsbHostSupported = true, usbManagerAvailable = true, hasCameraPermission = true)
        var phoneBindCalls = 0
        var phoneReleaseCalls = 0
        var phoneYoloAttachCalls = 0
        val eventsLog = bridge.eventsLog

        val coordinator = MobilitySessionCoordinator(
            directUvcBridge = bridge,
            preferences = prefs,
            objectDetector = detector,
            yoloAnalyzer = analyzer,
            analysisExecutor = DirectExecutor(),
            speechController = speech,
            elapsedTimeProvider = { nowElapsedMs },
            healthConfig = PerceptionHealthConfig(waitingFrameTimeoutMs = 3_000L, staleFrameTimeoutMs = 2_000L),
            getCameraXState = { camXState },
            getCameraXFrameDiagnostics = { frameDiag },
            getUsbSnapshot = { usbSnap },
            onBindPhoneCameraX = {
                phoneBindCalls++
                camXState = CameraState.Streaming
                eventsLog.add("camX:bind")
            },
            onReleasePhoneCameraX = { target ->
                phoneReleaseCalls++
                camXState = target
                eventsLog.add("camX:release($target)")
            },
            onAttachPhoneYoloAnalyzer = {
                phoneYoloAttachCalls++
                eventsLog.add("camX:attachYolo")
            },
            onClearFrameAnalyzers = { eventsLog.add("camX:clearAnalyzers") },
            onStartUsbHostMonitoring = { eventsLog.add("usb:start") },
            onStopUsbHostMonitoring = { eventsLog.add("usb:stop") }
        ).also { coord ->
            bridge.onStateChangeHook = { st -> coord.onUvcStateChanged(st) }
            analyzer.onEvaluationUpdated = { coord.onYoloEvaluationUpdated() }
        }

        return Harness(
            coordinator = coordinator,
            bridge = bridge,
            prefs = prefs,
            detector = detector,
            speech = speech,
            analyzer = analyzer,
            advanceClock = { delta -> nowElapsedMs += delta },
            setUsbSnapshot = { usbSnap = it },
            getPhoneBindCalls = { phoneBindCalls },
            getPhoneReleaseCalls = { phoneReleaseCalls },
            getPhoneYoloAttachCalls = { phoneYoloAttachCalls },
            eventsLog = eventsLog
        )
    }

    private data class Harness(
        val coordinator: MobilitySessionCoordinator,
        val bridge: FakeDirectUvcBridge,
        val prefs: InMemoryMobilityCameraPreferencesRepository,
        val detector: FakeDetector,
        val speech: RecordingSpeechController,
        val analyzer: YoloFrameAnalyzer,
        val advanceClock: (Long) -> Unit,
        val setUsbSnapshot: (UsbHostDiagnosticSnapshot) -> Unit,
        val getPhoneBindCalls: () -> Int,
        val getPhoneReleaseCalls: () -> Int,
        val getPhoneYoloAttachCalls: () -> Int,
        val eventsLog: MutableList<String>
    )

    @Test
    fun preferenceRepository_defaultsToPhoneCamera640x480_andPersistsAcrossRestartsWithoutNodePaths() {
        val sharedPrefs = InMemorySharedPreferences()
        val fakeCtx = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sharedPrefs
        }

        val repo1 = SharedPreferencesMobilityCameraPreferencesRepository(fakeCtx)
        assertEquals(MobilityCameraSourcePreference.PHONE_CAMERA, repo1.preferredSource.value)
        assertEquals(UvcResolution.DEFAULT_CONSERVATIVE, repo1.preferredUvcResolution.value)

        repo1.setPreferredSource(MobilityCameraSourcePreference.USB_WEBCAM)
        repo1.setPreferredUvcResolution(UvcResolution(1280, 720))

        // Recreate repository -> simulates app restart
        val repo2 = SharedPreferencesMobilityCameraPreferencesRepository(fakeCtx)
        assertEquals(MobilityCameraSourcePreference.USB_WEBCAM, repo2.preferredSource.value)
        assertEquals(UvcResolution(1280, 720), repo2.preferredUvcResolution.value)
        assertFalse(
            "Temporary USB device-node paths must never be persisted",
            sharedPrefs.all.values.any { it.toString().contains("/dev/bus/usb") }
        )
    }

    @Test
    fun missingPreferredUsbWebcam_staysUnavailableWithoutSilentFallbackToPhoneCamera() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.USB_WEBCAM)
        h.coordinator.startMobilityAssistance()

        assertEquals(0, h.getPhoneBindCalls())
        assertEquals(1, h.bridge.startPreviewCalls)
        assertEquals(UvcResolution.DEFAULT_CONSERVATIVE, h.bridge.selectedResolutionRequested)

        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.DISCONNECTED,
                statusMessage = "No UVC webcam attached",
                lastError = "No USB Video Class (UVC) camera found."
            )
        )

        assertEquals(MobilityCameraSourcePreference.USB_WEBCAM, h.prefs.preferredSource.value)
        assertEquals(MobilityCameraStatus.UNAVAILABLE, h.coordinator.mobilityCameraState.value.status)
        assertEquals(PerceptionHealthState.UNAVAILABLE, h.coordinator.perceptionHealth.value.state)
        assertEquals(0, h.getPhoneBindCalls())
    }

    @Test
    fun usbPermissionDenial_movesToPermissionRequired_andRetryRecoversCleanly() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.USB_WEBCAM)
        val dev = webcamIdentity()
        h.coordinator.startMobilityAssistance()

        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.PERMISSION_REQUIRED,
                activeDevice = dev,
                hasUsbPermission = false,
                statusMessage = "USB permission denied",
                lastError = "USB host permission was denied."
            )
        )
        assertEquals(MobilityCameraStatus.PERMISSION_REQUIRED, h.coordinator.mobilityCameraState.value.status)
        assertNull(h.bridge.frameConsumer)

        // Retry after user re-grants permission
        h.coordinator.retryMobilityCamera()
        assertEquals(1, h.bridge.retryCalls)

        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 3L,
                activeDevice = dev,
                hasUsbPermission = true,
                negotiatedResolution = UvcResolution(640, 480),
                frameMetadata = UvcFrameMetadata(
                    width = 640,
                    height = 480,
                    lastValidFrameElapsedMs = 10_000L,
                    validFrameCount = 1L
                )
            )
        )
        assertTrue(h.bridge.frameConsumer != null)
        h.bridge.frameConsumer!!.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 3L, arrivalElapsedMs = 10_000L))
        assertEquals(PerceptionHealthState.OPERATIONAL, h.coordinator.perceptionHealth.value.state)
        assertEquals(MobilityCameraStatus.STREAMING, h.coordinator.mobilityCameraState.value.status)
    }

    @Test
    fun sourceSwitching_serializesReleaseBeforeAttach_andRejectsPreviousSourceCallbacks() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.PHONE_CAMERA)
        h.coordinator.startMobilityAssistance()
        assertEquals(1, h.getPhoneBindCalls())
        val phoneGen = h.analyzer.currentGeneration()

        // Switch to USB webcam
        h.eventsLog.clear()
        h.coordinator.selectMobilityCameraSource(MobilityCameraSourcePreference.USB_WEBCAM)
        val stopIdx = h.eventsLog.indexOfFirst { it.startsWith("camX:release") }
        val startUvcIdx = h.eventsLog.indexOf("uvc:startPreview(640x480)")
        assertTrue("Phone CameraX must release before Direct UVC opens", stopIdx in 0 until startUvcIdx)
        assertTrue(h.analyzer.currentGeneration() > phoneGen)

        // Stale CameraX callback from old generation is rejected even if phone detector previously had detections
        h.detector.nextDetections = listOf(Detection("person", 0.9f, BoundingBox(0.3f, 0.3f, 0.7f, 0.8f)))
        val stalePhoneTimings = h.analyzer.analyzeFrameWithGeneration(
            fakeFrame(CameraFrameSource.CAMERAX, phoneGen, 10_050L),
            capturedGeneration = phoneGen
        )
        assertFalse(stalePhoneTimings.published)
        assertTrue(h.analyzer.yoloState.value.detections.isEmpty())

        // Now connect UVC, then explicitly switch back to Phone Camera
        val dev = webcamIdentity()
        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 5L,
                activeDevice = dev,
                hasUsbPermission = true,
                frameMetadata = UvcFrameMetadata(width = 640, height = 480, validFrameCount = 1L, lastValidFrameElapsedMs = 10_100L)
            )
        )
        h.eventsLog.clear()
        h.coordinator.selectMobilityCameraSource(MobilityCameraSourcePreference.PHONE_CAMERA)
        val uvcStopIdx = h.eventsLog.indexOf("uvc:stopPreview")
        val camBindIdx = h.eventsLog.indexOf("camX:bind")
        assertTrue("UVC must stop before Phone CameraX binds", uvcStopIdx in 0 until camBindIdx)
        assertNull(h.bridge.frameConsumer)
    }

    @Test
    fun pauseAndResume_stopsAcquisitionClearsDetectionsAndPreservesDisabledReset() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.USB_WEBCAM)
        val dev = webcamIdentity()
        h.coordinator.startMobilityAssistance()
        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 2L,
                activeDevice = dev,
                hasUsbPermission = true,
                frameMetadata = UvcFrameMetadata(width = 640, height = 480, validFrameCount = 1L, lastValidFrameElapsedMs = 10_000L)
            )
        )
        h.detector.nextDetections = listOf(Detection("person", 0.9f, BoundingBox(0.3f, 0.2f, 0.7f, 0.9f)))
        h.bridge.frameConsumer!!.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 2L, arrivalElapsedMs = 10_000L))
        assertEquals(1, h.analyzer.yoloState.value.detections.size)

        // Pause -> stops UVC preview & frame consumer, clears detections, deactivates generation
        h.coordinator.pauseMobilityAssistance()
        assertTrue(h.coordinator.isMobilityPaused)
        assertEquals(MobilityCameraStatus.PAUSED, h.coordinator.mobilityCameraState.value.status)
        assertEquals(PerceptionHealthState.INACTIVE, h.coordinator.perceptionHealth.value.state)
        assertNull(h.bridge.frameConsumer)
        assertTrue(h.analyzer.yoloState.value.detections.isEmpty())
        assertFalse(h.analyzer.isGenerationActive())

        // Calling reset() while paused must NOT accidentally re-enable analysis!
        h.analyzer.reset()
        assertFalse("reset() must preserve inactive state while paused", h.analyzer.isGenerationActive())

        // Resume -> clears paused flag, starts fresh acquisition and waits for fresh inference
        h.advanceClock(300L)
        h.coordinator.resumeMobilityAssistance()
        assertFalse(h.coordinator.isMobilityPaused)
        assertTrue(h.bridge.startPreviewCalls >= 2)
    }

    @Test
    fun usbDisconnectDuringInference_stopsObstaclePreservesSos_speaksOnceAndReannouncesOnlyAfterValidInference() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.USB_WEBCAM)
        val dev = webcamIdentity()
        h.coordinator.startMobilityAssistance()

        // Active SOS emergency alert present
        h.speech.submit(SpeechEvent(message = "Emergency SOS active", source = SpeechSource.SOS, priority = SpeechPriority.IMMEDIATE_SAFETY))

        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 10L,
                activeDevice = dev,
                hasUsbPermission = true,
                frameMetadata = UvcFrameMetadata(width = 640, height = 480, validFrameCount = 1L, lastValidFrameElapsedMs = 10_000L)
            )
        )
        h.detector.nextDetections = listOf(Detection("person", 0.9f, BoundingBox(0.3f, 0.2f, 0.7f, 0.9f)))
        h.bridge.frameConsumer!!.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 10L, arrivalElapsedMs = 10_000L))

        // Duplicate disconnect callbacks arrive
        val disc = UvcDiagnosticState(
            isSupportedInBuild = true,
            sessionState = UvcSessionState.DISCONNECTED,
            statusMessage = "USB webcam disconnected",
            lastError = "Detached"
        )
        h.bridge.emitState(disc)
        h.bridge.emitState(disc)

        assertNull(h.bridge.frameConsumer)
        assertTrue(h.analyzer.yoloState.value.detections.isEmpty())
        assertEquals(PerceptionHealthState.UNAVAILABLE, h.coordinator.perceptionHealth.value.state)
        assertTrue("Emergency SOS speech must remain active on USB disconnect", h.speech.activeSosAlive)
        val disconnectSpeeches = h.speech.events.filter { it.message.contains("USB camera disconnected") }
        assertEquals("Duplicate detach callbacks must emit notification once", 1, disconnectSpeeches.size)
        assertEquals(SpeechPriority.HIGH, disconnectSpeeches.first().priority)

        // Reconnect: STREAMING before first valid inference must NOT yet announce restored availability
        h.advanceClock(500L)
        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 11L,
                activeDevice = dev,
                hasUsbPermission = true,
                frameMetadata = UvcFrameMetadata(width = 640, height = 480, validFrameCount = 1L, lastValidFrameElapsedMs = 10_500L)
            )
        )
        assertEquals(0, h.speech.events.count { it.message.contains("USB camera connected") })

        // First valid inference completes -> now announces restored availability once
        h.bridge.frameConsumer!!.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 11L, arrivalElapsedMs = 10_500L))
        assertEquals(1, h.speech.events.count { it.message.contains("USB camera connected. Obstacle detection active.") })
    }

    @Test
    fun modeExitAndCameraTestOwnership_preserveMobilityPreferenceAndPreventUvcLeakToRead() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.USB_WEBCAM)
        h.coordinator.startMobilityAssistance()

        // Switch from NAVIGATE to READ -> stops UVC, preserves USB_WEBCAM preference for future NAVIGATE return
        h.coordinator.onModeChanged(VisionMode.READ, enrollmentActive = false)
        assertTrue(h.bridge.stopPreviewCalls >= 1)
        assertNull(h.bridge.frameConsumer)
        assertEquals(MobilityCameraSourcePreference.USB_WEBCAM, h.prefs.preferredSource.value)
        assertFalse(h.coordinator.isMobilityAssistanceActive)

        // Camera Test diagnostic session toggles UVC detection -> exiting diagnostics preserves saved mobility preference
        h.coordinator.setDiagnosticFlags(
            isDiagnosticActive = true,
            isDirectUvcSelected = true,
            cameraXDetectionRequested = false,
            uvcDetectionRequested = true
        )
        h.coordinator.setDiagnosticFlags(
            isDiagnosticActive = false,
            isDirectUvcSelected = false,
            cameraXDetectionRequested = false,
            uvcDetectionRequested = false
        )
        assertEquals(MobilityCameraSourcePreference.USB_WEBCAM, h.prefs.preferredSource.value)
    }

    @Test
    fun transientInferenceErrorRecoversAcrossSourceSwitch_andHealthDetectsStaleFramesWithoutCallbacks() {
        val h = buildHarness(initialPref = MobilityCameraSourcePreference.USB_WEBCAM)
        h.coordinator.startMobilityAssistance()
        val dev = webcamIdentity()
        h.bridge.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 4L,
                activeDevice = dev,
                hasUsbPermission = true,
                frameMetadata = UvcFrameMetadata(width = 640, height = 480, validFrameCount = 1L, lastValidFrameElapsedMs = 10_000L)
            )
        )

        // Transient error occurs on USB webcam
        h.detector.throwTransientErrorNext = true
        h.bridge.frameConsumer!!.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 4L, arrivalElapsedMs = 10_000L))
        assertTrue(h.detector.state.value is DetectorState.InferenceError)

        // Switching to Phone Camera recovers the transient error cleanly
        h.coordinator.selectMobilityCameraSource(MobilityCameraSourcePreference.PHONE_CAMERA)
        assertTrue("Old InferenceError must not block newly selected source", h.detector.state.value is DetectorState.Ready)

        // Valid inference succeeds on Phone Camera -> OPERATIONAL
        h.analyzer.analyzeFrameWithGeneration(
            fakeFrame(CameraFrameSource.CAMERAX, h.analyzer.currentGeneration(), 10_200L),
            capturedGeneration = h.analyzer.currentGeneration()
        )
        assertEquals(PerceptionHealthState.OPERATIONAL, h.coordinator.perceptionHealth.value.state)

        // Silence for > staleInferenceTimeoutMs (2500ms) -> health transitions to STALE even without callbacks
        h.advanceClock(3_000L)
        h.coordinator.refreshPerceptionHealth()
        assertEquals(PerceptionHealthState.STALE, h.coordinator.perceptionHealth.value.state)
    }

    @Test
    fun yoloAnalyzerAndSpeechArbitrator_syncInitialGenerationWithoutReset_andRejectOutOfOrderInvalidation() {
        val h = buildHarness()
        h.detector.nextDetections = listOf(Detection("person", 0.92f, BoundingBox(0.30f, 0.20f, 0.70f, 0.85f)))

        // Very first frame at initial gen=1L must speak immediately without needing prior reset/invalidate
        val initialGen = h.analyzer.currentGeneration()
        assertEquals(1L, initialGen)
        val firstTimings = h.analyzer.analyzeFrameWithGeneration(
            fakeFrame(CameraFrameSource.CAMERAX, initialGen, 10_000L),
            capturedGeneration = initialGen
        )
        assertTrue(firstTimings.published)
        assertTrue(
            "Initial gen=1L obstacle alert must be accepted by SpeechEventArbitrator",
            h.speech.events.any { it.source == SpeechSource.OBSTACLE }
        )

        // Advance generation to 5L and submit valid gen=5L obstacle alert, then attempt out-of-order invalidation(2L)
        val arbitrator = h.analyzer.speechEventArbitrator!!
        arbitrator.invalidateGeneration(newGeneration = 5L, stopActiveSpeech = true)
        arbitrator.invalidateGeneration(newGeneration = 2L, stopActiveSpeech = true)

        // Alert submitted under current gen=5L must still be accepted despite out-of-order gen=2L call
        val preCount = h.speech.events.size
        arbitrator.submitForGeneration(
            listOf(
                com.bibin.visioneye.fusion.decision.AlertCandidate(
                    id = "gen5_chair",
                    label = "chair",
                    message = "Chair ahead.",
                    priority = com.bibin.visioneye.fusion.decision.AlertPriority.IMMEDIATE_OBSTACLE,
                    proximityLevel = com.bibin.visioneye.fusion.decision.ProximityLevel.NEAR,
                    direction = com.bibin.visioneye.fusion.decision.Direction.AHEAD,
                    deduplicationKey = "chair_gen5"
                )
            ),
            generation = 5L
        )
        assertEquals(preCount + 1, h.speech.events.size)

        // Mode switches to CURRENCY, PEOPLE, NAVIGATION, SOS must release UVC and preserve saved preference
        h.prefs.setPreferredSource(MobilityCameraSourcePreference.USB_WEBCAM)
        for (mode in listOf(VisionMode.CURRENCY, VisionMode.PEOPLE, VisionMode.NAVIGATION, VisionMode.SOS)) {
            h.coordinator.startMobilityAssistance()
            h.coordinator.onModeChanged(mode, enrollmentActive = false)
            assertFalse(h.coordinator.isMobilityAssistanceActive)
            assertEquals(MobilityCameraSourcePreference.USB_WEBCAM, h.prefs.preferredSource.value)
        }
    }
}
