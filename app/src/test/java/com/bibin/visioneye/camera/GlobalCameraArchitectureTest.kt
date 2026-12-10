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
import com.bibin.visioneye.camera.external.CameraSourceType
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraFrameMetadata
import com.bibin.visioneye.camera.frame.CameraFramePixelFormat
import com.bibin.visioneye.camera.frame.CameraFrameSource
import com.bibin.visioneye.camera.frame.FrameBufferOwnership
import com.bibin.visioneye.camera.source.ActiveCameraConsumer
import com.bibin.visioneye.camera.source.CameraSessionCoordinator
import com.bibin.visioneye.camera.source.GlobalCameraSource
import com.bibin.visioneye.camera.source.InMemoryGlobalCameraPreferencesRepository
import com.bibin.visioneye.camera.source.SharedPreferencesGlobalCameraPreferencesRepository
import com.bibin.visioneye.camera.source.UvcAutomaticResolutionPolicy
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
 * Deterministic JVM regression tests for the M1.1R-A Global Camera Architecture:
 * - Unified global camera preference & one-time migration from legacy mobility prefs
 * - Home camera-switch toggle without triggering camera acquisition
 * - Consumer routing ([ActiveCameraConsumer]) & strict non-fallback for unsupported USB consumers
 * - Mutual exclusion between Phone CameraX and Direct UVC backends
 * - UVC automatic resolution selection constrained to device capabilities
 * - Backgrounding vs intentional pause semantics & USB permission pause preservation
 * - Disconnect/reconnect speech alerts & emergency/SOS speech preservation
 * - Camera Test diagnostic override isolation
 */
class GlobalCameraArchitectureTest {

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
        var lastRequestedResolution: UvcResolution? = null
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
            lastRequestedResolution = requestedResolution
            eventsLog.add("uvc:startPreview(${requestedResolution.sizeKey})")
        }

        override fun selectResolution(resolution: UvcResolution) {
            lastRequestedResolution = resolution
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
                arrivalTimestampMs = arrivalElapsedMs,
                sensorTimestampNs = arrivalElapsedMs * 1_000_000L,
                bufferOwnership = FrameBufferOwnership.COPIED_OWNED_BUFFER
            )
            override fun toBitmap(): Bitmap = bmp
            override fun close() {}
        }
    }

    private class Harness(
        initialPref: GlobalCameraSource = GlobalCameraSource.PHONE_CAMERA
    ) {
        var nowMs = 1_000L
        val prefs = InMemoryGlobalCameraPreferencesRepository(initialPref)
        val uvc = FakeDirectUvcBridge()
        val detector = FakeDetector()
        val speech = RecordingSpeechController()
        val decisionEngine = DefaultDecisionEngine(DecisionConfig(cooldownPeriodMs = 4_000L))
        val yoloAnalyzer = YoloFrameAnalyzer(
            objectDetector = detector,
            decisionEngine = decisionEngine,
            speechController = speech,
            elapsedTimeProvider = { nowMs }
        )

        var cameraXState: CameraState = CameraState.Idle
        var cameraXDiagnostics = FrameAnalysisDiagnostics()
        var usbSnapshot = UsbHostDiagnosticSnapshot(
            isUsbHostSupported = true,
            usbManagerAvailable = true,
            hasCameraPermission = true
        )
        var phoneBindCount = 0
        var phoneReleaseCount = 0
        val attachedConsumers = mutableListOf<ActiveCameraConsumer>()
        var clearAnalyzersCount = 0
        var startUsbMonitorCount = 0
        var stopUsbMonitorCount = 0

        val eventsLog: MutableList<String> = uvc.eventsLog

        val coordinator = CameraSessionCoordinator(
            directUvcBridge = uvc,
            preferences = prefs,
            objectDetector = detector,
            yoloAnalyzer = yoloAnalyzer,
            analysisExecutor = DirectExecutor(),
            targetAnalysisFps = 100.0,
            speechController = speech,
            elapsedTimeProvider = { nowMs },
            healthConfig = PerceptionHealthConfig(
                initializingGracePeriodMs = 1_500L,
                staleFrameThresholdMs = 3_000L,
                staleInferenceThresholdMs = 3_000L,
                maxConsecutiveErrorsBeforeDegraded = 2,
                maxConsecutiveErrorsBeforeError = 4
            ),
            getCameraXState = { cameraXState },
            getCameraXFrameDiagnostics = { cameraXDiagnostics },
            getUsbSnapshot = { usbSnapshot },
            onBindPhoneCameraX = {
                phoneBindCount++
                eventsLog.add("camerax:bind")
            },
            onReleasePhoneCameraX = { targetState ->
                phoneReleaseCount++
                cameraXState = targetState
                eventsLog.add("camerax:release($targetState)")
            },
            onAttachConsumerAnalyzer = { consumer ->
                attachedConsumers.add(consumer)
                eventsLog.add("analyzer:attach(${consumer.name})")
            },
            onClearFrameAnalyzers = {
                clearAnalyzersCount++
                eventsLog.add("analyzer:clear")
            },
            onStartUsbHostMonitoring = {
                startUsbMonitorCount++
                eventsLog.add("usb:startMonitoring")
            },
            onStopUsbHostMonitoring = {
                stopUsbMonitorCount++
                eventsLog.add("usb:stopMonitoring")
            }
        )

        init {
            yoloAnalyzer.onEvaluationUpdated = { coordinator.onYoloEvaluationUpdated() }
            uvc.onStateChangeHook = { snap -> coordinator.onUvcStateChanged(snap) }
        }
    }

    private fun attachUsbWebcam(h: Harness, productName: String = "USB Composite Device", granted: Boolean = true) {
        h.usbSnapshot = UsbHostDiagnosticSnapshot(
            isUsbHostSupported = true,
            usbManagerAvailable = true,
            hasCameraPermission = true,
            rawDeviceCount = 1,
            inspectedDeviceCount = 1,
            devices = listOf(
                UsbDeviceDiagnostic(
                    deviceName = "/dev/bus/usb/001/002",
                    productName = productName,
                    vendorId = 0x4C4A,
                    productId = 0x4A55,
                    deviceClass = 239,
                    deviceClassLabel = "Miscellaneous",
                    hasVideoClassInterface = true,
                    hasPermission = granted,
                    interfaces = listOf(
                        UsbInterfaceDiagnostic(0, 14, "Video Control", 1, 0, true)
                    )
                )
            )
        )
        h.coordinator.onUsbSnapshotUpdated()
    }

    // -------------------------------------------------------------------------
    // 1. Global preference persistence & one-time legacy migration
    // -------------------------------------------------------------------------

    @Test
    fun globalPreference_defaultsToPhoneAndMigratesLegacyMobilityPreferenceOnce() {
        val globalPrefs = InMemorySharedPreferences()
        val legacyPrefs = InMemorySharedPreferences()
        legacyPrefs.edit()
            .putString(SharedPreferencesGlobalCameraPreferencesRepository.LEGACY_KEY_SOURCE, "usb_webcam")
            .putInt("preferred_uvc_res_width", 1280)
            .putInt("preferred_uvc_res_height", 720)
            .apply()

        val repo = SharedPreferencesGlobalCameraPreferencesRepository(
            prefs = globalPrefs,
            legacyPrefsProvider = { legacyPrefs }
        )

        assertEquals(GlobalCameraSource.USB_WEBCAM, repo.preferredSource.value)
        assertFalse(legacyPrefs.contains(SharedPreferencesGlobalCameraPreferencesRepository.LEGACY_KEY_SOURCE))
        assertFalse(legacyPrefs.contains("preferred_uvc_res_width"))
        assertTrue(globalPrefs.getBoolean(SharedPreferencesGlobalCameraPreferencesRepository.KEY_LEGACY_MIGRATED, false))

        // Changing global preference afterward must NOT re-read legacy store
        repo.setPreferredSource(GlobalCameraSource.PHONE_CAMERA)
        legacyPrefs.edit()
            .putString(SharedPreferencesGlobalCameraPreferencesRepository.LEGACY_KEY_SOURCE, "usb_webcam")
            .apply()
        val repoReloaded = SharedPreferencesGlobalCameraPreferencesRepository(
            prefs = globalPrefs,
            legacyPrefsProvider = { legacyPrefs }
        )
        assertEquals(GlobalCameraSource.PHONE_CAMERA, repoReloaded.preferredSource.value)
    }

    // -------------------------------------------------------------------------
    // 2. Home camera toggle: clean confirmation without starting acquisition
    // -------------------------------------------------------------------------

    @Test
    fun homeCameraToggle_updatesGlobalPreferenceAndSpeaksConfirmationWithoutStartingCamera() {
        val h = Harness(initialPref = GlobalCameraSource.PHONE_CAMERA)
        h.coordinator.startHomeUsbMonitoring()

        assertEquals(1, h.startUsbMonitorCount)
        assertEquals(1, h.uvc.startMonitoringCalls)
        assertEquals(0, h.phoneBindCount)
        assertEquals(0, h.uvc.startPreviewCalls)

        // Toggle PHONE -> USB (no webcam plugged yet)
        val firstNext = h.coordinator.toggleGlobalCameraSource()
        assertEquals(GlobalCameraSource.USB_WEBCAM, firstNext)
        assertEquals(GlobalCameraSource.USB_WEBCAM, h.prefs.preferredSource.value)
        assertEquals("USB webcam selected. Camera not connected.", h.speech.events.last().message)
        assertEquals(0, h.phoneBindCount)
        assertEquals(0, h.uvc.startPreviewCalls)

        // Plug webcam in, toggle back to PHONE, then back to USB (connected)
        attachUsbWebcam(h)
        val backToPhone = h.coordinator.toggleGlobalCameraSource()
        assertEquals(GlobalCameraSource.PHONE_CAMERA, backToPhone)
        assertEquals("Phone camera selected.", h.speech.events.last().message)

        val toUsbConnected = h.coordinator.toggleGlobalCameraSource()
        assertEquals(GlobalCameraSource.USB_WEBCAM, toUsbConnected)
        assertEquals("USB webcam selected.", h.speech.events.last().message)
        assertEquals(0, h.phoneBindCount)
        assertEquals(0, h.uvc.startPreviewCalls)

        h.coordinator.stopHomeUsbMonitoring()
        assertEquals(1, h.stopUsbMonitorCount)
        assertEquals(1, h.uvc.stopMonitoringCalls)
    }

    // -------------------------------------------------------------------------
    // 3. Disconnection does NOT mutate global preference; zero silent fallback
    // -------------------------------------------------------------------------

    @Test
    fun usbWebcamUnplugged_retainsGlobalSelectionAndNeverFallsBackToPhoneCamera() {
        val h = Harness(initialPref = GlobalCameraSource.USB_WEBCAM)
        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)

        assertEquals(1, h.uvc.startPreviewCalls)
        assertEquals(0, h.phoneBindCount)

        val id = UvcUsbDeviceIdentity("/dev/bus/usb/001/002", "USB Composite Device", 0x4C4A, 0x4A55)
        h.uvc.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.DISCONNECTED,
                sessionGeneration = 2L,
                activeDevice = id,
                lastError = "USB camera detached"
            )
        )

        assertEquals(GlobalCameraSource.USB_WEBCAM, h.prefs.preferredSource.value)
        assertEquals(CameraSessionLifecycleState.UNAVAILABLE, h.coordinator.globalCameraState.value.lifecycleState)
        assertNull(h.coordinator.globalCameraState.value.activeSource)
        assertEquals(0, h.phoneBindCount)
        assertTrue(h.speech.events.any { it.message == "USB camera disconnected. Assistance unavailable." })
    }

    // -------------------------------------------------------------------------
    // 4. Non-migrated consumers refuse silent Phone CameraX fallback under USB
    // -------------------------------------------------------------------------

    @Test
    fun unmigratedConsumers_whenUsbSelected_reportUnsupportedAndNeverOpenPhoneCameraX() {
        val h = Harness(initialPref = GlobalCameraSource.USB_WEBCAM)
        val unmigratedConsumers = listOf(
            ActiveCameraConsumer.READ_TEXT,
            ActiveCameraConsumer.CURRENCY_RECOGNITION,
            ActiveCameraConsumer.PEOPLE_RECOGNITION,
            ActiveCameraConsumer.FACE_ENROLLMENT
        )

        unmigratedConsumers.forEach { consumer ->
            h.coordinator.startConsumer(consumer)
            val state = h.coordinator.globalCameraState.value
            assertEquals(CameraSessionLifecycleState.UNSUPPORTED_SOURCE, state.lifecycleState)
            assertFalse(state.isSelectedSourceSupportedByActiveConsumer)
            assertEquals(
                "This mode does not support the selected camera yet. Return Home to use the phone camera.",
                state.userStatusMessage
            )
            assertEquals("Consumer $consumer must not open Phone CameraX", 0, h.phoneBindCount)
            assertEquals("Consumer $consumer must not start Direct UVC", 0, h.uvc.startPreviewCalls)
        }

        // Switching global preference back to PHONE_CAMERA allows Read Text cleanly
        h.coordinator.toggleGlobalCameraSource()
        assertEquals(GlobalCameraSource.PHONE_CAMERA, h.prefs.preferredSource.value)
        h.coordinator.startConsumer(ActiveCameraConsumer.READ_TEXT)
        assertEquals(1, h.phoneBindCount)
        assertTrue(h.attachedConsumers.contains(ActiveCameraConsumer.READ_TEXT))
    }

    // -------------------------------------------------------------------------
    // 5. Obstacle Detection works on Phone & USB with clean mutual exclusion
    // -------------------------------------------------------------------------

    @Test
    fun obstacleDetection_mutualExclusionBetweenPhoneAndUsb_usesAutomaticUvcResolution() {
        val h = Harness(initialPref = GlobalCameraSource.PHONE_CAMERA)
        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)

        assertEquals(1, h.phoneBindCount)
        assertEquals(0, h.uvc.startPreviewCalls)
        assertEquals(ActiveCameraConsumer.OBSTACLE_DETECTION, h.attachedConsumers.last())

        // Simulate Phone streaming
        h.cameraXState = CameraState.Streaming
        h.cameraXDiagnostics = FrameAnalysisDiagnostics(
            receivedFrameCount = 3L,
            lastFrameElapsedMs = h.nowMs
        )
        h.coordinator.refreshStates()
        assertEquals(GlobalCameraSource.PHONE_CAMERA, h.coordinator.globalCameraState.value.activeSource)

        // Toggle global source to USB_WEBCAM and re-enter Obstacle Detection -> Phone released cleanly
        h.coordinator.stopConsumer()
        assertEquals(CameraSessionLifecycleState.IDLE, h.coordinator.globalCameraState.value.lifecycleState)
        h.coordinator.toggleGlobalCameraSource()
        attachUsbWebcam(h)
        h.eventsLog.clear()

        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)

        assertEquals(1, h.uvc.startPreviewCalls)
        assertEquals(UvcResolution(640, 480), h.uvc.lastRequestedResolution)
        val releaseIdx = h.eventsLog.indexOfFirst { it.startsWith("camerax:release") }
        val startUvcIdx = h.eventsLog.indexOfFirst { it.startsWith("uvc:startPreview") }
        assertTrue("CameraX must release before Direct UVC starts", releaseIdx in 0 until startUvcIdx)

        // Emit UVC STREAMING + deliver valid frame -> ACTIVE
        val id = UvcUsbDeviceIdentity("/dev/bus/usb/001/002", "USB Composite Device", 0x4C4A, 0x4A55)
        h.uvc.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 10L,
                activeDevice = id,
                hasUsbPermission = true
            )
        )
        assertEquals(CameraSessionLifecycleState.WAITING_FOR_FRAMES, h.coordinator.globalCameraState.value.lifecycleState)

        h.nowMs += 200L
        h.uvc.frameConsumer?.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 10L, arrivalElapsedMs = h.nowMs))

        assertEquals(CameraSessionLifecycleState.ACTIVE, h.coordinator.globalCameraState.value.lifecycleState)
        assertEquals(GlobalCameraSource.USB_WEBCAM, h.coordinator.globalCameraState.value.activeSource)
    }

    // -------------------------------------------------------------------------
    // 6. Automatic UVC resolution selection policy respects device capabilities
    // -------------------------------------------------------------------------

    @Test
    fun automaticResolutionPolicy_prefersTaskAppropriateSupportedSizesWithoutHardcoding() {
        val deviceCaps720p = listOf(
            UvcResolution(1280, 720),
            UvcResolution(640, 480),
            UvcResolution(352, 288)
        )
        val obstacleRes = UvcAutomaticResolutionPolicy.resolveForConsumer(
            ActiveCameraConsumer.OBSTACLE_DETECTION,
            deviceCaps720p
        )
        assertEquals(UvcResolution(640, 480), obstacleRes)

        val readRes = UvcAutomaticResolutionPolicy.resolveForConsumer(
            ActiveCameraConsumer.READ_TEXT,
            deviceCaps720p
        )
        assertEquals(UvcResolution(1280, 720), readRes)

        // If a lower-resolution webcam only reports 800x600 & 320x240, never request 640x480 or 1280x720
        val exoticCaps = listOf(UvcResolution(800, 600), UvcResolution(320, 240))
        val closestObstacle = UvcAutomaticResolutionPolicy.resolveForConsumer(
            ActiveCameraConsumer.OBSTACLE_DETECTION,
            exoticCaps
        )
        assertEquals(UvcResolution(800, 600), closestObstacle)
    }

    // -------------------------------------------------------------------------
    // 7. Disconnect & reconnect speech alerts + manual pause & backgrounding
    // -------------------------------------------------------------------------

    @Test
    fun backgroundStopAndStart_preservesManualPauseAndUsbPermissionDialogState() {
        val h = Harness(initialPref = GlobalCameraSource.USB_WEBCAM)
        attachUsbWebcam(h)
        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)

        // Manual pause must NOT be cleared by background ON_STOP -> ON_START
        h.coordinator.pauseAssistance()
        assertTrue(h.coordinator.isPausedByUser)
        assertEquals(CameraSessionLifecycleState.PAUSED, h.coordinator.globalCameraState.value.lifecycleState)

        h.coordinator.handleAppBackgroundStop()
        h.coordinator.handleAppForegroundStart()
        assertTrue(h.coordinator.isPausedByUser)
        assertEquals(CameraSessionLifecycleState.PAUSED, h.coordinator.globalCameraState.value.lifecycleState)

        // Resume puts us back into acquisition; now WAITING_USB_PERMISSION must survive ON_STOP (OS dialog)
        h.coordinator.resumeAssistance()
        val id = UvcUsbDeviceIdentity("/dev/bus/usb/001/002", "USB Composite Device", 0x4C4A, 0x4A55)
        h.uvc.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                sessionGeneration = 4L,
                activeDevice = id
            )
        )
        val stopPreviewBeforeBg = h.uvc.stopPreviewCalls
        h.coordinator.handleAppBackgroundStop()
        assertEquals(
            "Transient OS USB permission dialog must not tear down WAITING_USB_PERMISSION session",
            stopPreviewBeforeBg,
            h.uvc.stopPreviewCalls
        )
    }

    @Test
    fun disconnectAndReconnect_speaksOncePerEpisodeAndRestoresOnlyAfterValidInference() {
        val h = Harness(initialPref = GlobalCameraSource.USB_WEBCAM)
        attachUsbWebcam(h)
        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)

        val id = UvcUsbDeviceIdentity("/dev/bus/usb/001/002", "USB Composite Device", 0x4C4A, 0x4A55)
        h.uvc.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.DISCONNECTED,
                sessionGeneration = 11L,
                activeDevice = id,
                lastError = "USB detached"
            )
        )
        // Repeated disconnect event in same episode must not spam speech
        h.uvc.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.DISCONNECTED,
                sessionGeneration = 11L,
                activeDevice = id,
                lastError = "USB detached"
            )
        )
        assertEquals(1, h.speech.events.count { it.message == "USB camera disconnected. Assistance unavailable." })

        // Reconnect without frames yet -> still no reconnect confirmation speech
        h.uvc.emitState(
            UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.STREAMING,
                sessionGeneration = 12L,
                activeDevice = id,
                hasUsbPermission = true
            )
        )
        assertEquals(0, h.speech.events.count { it.message == "USB camera connected. Assistance active." })

        // First valid frame completes inference -> announcement fires once
        h.nowMs += 300L
        h.uvc.frameConsumer?.invoke(fakeFrame(CameraFrameSource.DIRECT_UVC, sessionId = 12L, arrivalElapsedMs = h.nowMs))
        assertEquals(1, h.speech.events.count { it.message == "USB camera connected. Assistance active." })
    }

    // -------------------------------------------------------------------------
    // 8. Non-camera modes release acquisition; Camera Test overrides preserve global pref
    // -------------------------------------------------------------------------

    @Test
    fun nonCameraModes_stopAcquisition_andDiagnosticOverridesNeverMutateGlobalPreference() {
        val h = Harness(initialPref = GlobalCameraSource.USB_WEBCAM)
        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)
        assertEquals(ActiveCameraConsumer.OBSTACLE_DETECTION, h.coordinator.activeConsumer)

        h.coordinator.onModeChanged(VisionMode.NAVIGATION, isEnrollmentActive = false)
        assertEquals(ActiveCameraConsumer.NONE, h.coordinator.activeConsumer)
        assertEquals(CameraSessionLifecycleState.IDLE, h.coordinator.globalCameraState.value.lifecycleState)
        assertEquals(GlobalCameraSource.USB_WEBCAM, h.prefs.preferredSource.value)

        h.coordinator.onModeChanged(VisionMode.SOS, isEnrollmentActive = false)
        assertEquals(ActiveCameraConsumer.NONE, h.coordinator.activeConsumer)
        assertFalse(h.speech.stoppedSources.any { it.first == SpeechSource.SOS })

        // Temporary Camera Test PHONE_BACK diagnostic override keeps global USB_WEBCAM intact
        h.coordinator.setDiagnosticSessionFlags(
            isDiagnosticActive = true,
            overrideSource = CameraSourceType.PHONE_BACK,
            cameraXDetectionRequested = true,
            uvcDetectionRequested = false
        )
        assertEquals(GlobalCameraSource.USB_WEBCAM, h.prefs.preferredSource.value)
        assertEquals(CameraSourceType.PHONE_BACK, h.coordinator.globalCameraState.value.diagnosticOverrideSource)
    }

    // -------------------------------------------------------------------------
    // 9. Emergency SOS speech is preserved when camera transitions occur
    // -------------------------------------------------------------------------

    @Test
    fun emergencySpeech_isNotClearedByCameraConsumerSwitchesOrStops() {
        val h = Harness(initialPref = GlobalCameraSource.PHONE_CAMERA)
        h.speech.submit(
            SpeechEvent(
                message = "Emergency alert active",
                source = SpeechSource.SOS,
                priority = SpeechPriority.EMERGENCY,
                mode = VisionMode.SOS
            )
        )

        h.coordinator.startConsumer(ActiveCameraConsumer.OBSTACLE_DETECTION)
        h.coordinator.pauseAssistance()
        h.coordinator.stopConsumer()

        assertTrue("Emergency SOS speech must stay active across camera state transitions", h.speech.activeSosAlive)
        assertFalse(h.speech.stoppedSources.any { it.first == SpeechSource.SOS })
    }
}
