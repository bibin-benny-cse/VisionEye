package com.bibin.visioneye.camera.uvc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import android.view.View
import androidx.core.content.ContextCompat
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.UvcCameraFrame
import com.bibin.visioneye.camera.frame.UvcReusableConversionBuffers
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IDeviceConnectCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.ausbc.render.env.RotateType
import com.jiangdg.ausbc.widget.AspectRatioTextureView
import com.jiangdg.usb.USBMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

fun createPlatformDirectUvcBridge(context: Context): DirectUvcBridge {
    return AndroidUvcPreviewBackend(context)
}

/**
 * Production Direct UVC acquisition backend built on com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0.
 *
 * Isolates UVC acquisition, keeps phone/CameraX pipelines separate, disables microphone capture
 * ([CameraRequest.AudioSource.NONE]), prefers 640x480 MJPEG initially, discovers device-supported
 * resolutions dynamically, validates raw decoded frames, and guards every callback with per-session
 * generation tracking plus monotonic first-frame and stall watchdogs.
 */
private class AndroidUvcPreviewBackend(
    context: Context
) : DirectUvcBridge {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usbManager: UsbManager? =
        appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _uvcState = MutableStateFlow(
        UvcDiagnosticState(
            isSupportedInBuild = true,
            sessionState = UvcSessionState.IDLE,
            statusMessage = "Ready for USB UVC check"
        )
    )
    override val uvcState: StateFlow<UvcDiagnosticState> = _uvcState.asStateFlow()

    private var cameraClient: MultiCameraClient? = null
    private var activeCamera: CameraUVC? = null
    private var activePreviewCallback: IPreviewDataCallBack? = null
    private var activeStateCallback: ICameraStateCallBack? = null
    private var activeDevice: UsbDevice? = null
    private var activeDeviceIdentity: UvcUsbDeviceIdentity? = null
    private var activeCtrlBlock: USBMonitor.UsbControlBlock? = null
    private var activeCtrlBlockDeviceName: String? = null
    private var previewTextureView: AspectRatioTextureView? = null

    @Volatile
    private var isMonitoring = false

    @Volatile
    private var isSurfaceReady = false

    @Volatile
    private var wantPreview = false

    @Volatile
    private var isOpeningSession = false

    @Volatile
    private var pendingResolution: UvcResolution = UvcResolution.DEFAULT_CONSERVATIVE

    @Volatile
    private var stateEnteredElapsedMs: Long = 0L

    @Volatile
    private var frameConsumer: ((CameraFrame) -> Unit)? = null

    private val uvcConversionBuffers = UvcReusableConversionBuffers()

    private val sessionGeneration = AtomicLong(0L)
    private val validFrameCounter = AtomicLong(0L)
    private val invalidFrameCounter = AtomicLong(0L)
    private val metricsLock = Any()
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrameCount = 0L
    private var lastUiEmitMs = 0L

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (!isMonitoring) return
            val state = _uvcState.value
            val outcome = UvcSessionPolicy.evaluateWatchdog(
                sessionState = state.sessionState,
                stateEnteredElapsedMs = stateEnteredElapsedMs,
                lastValidFrameElapsedMs = state.frameMetadata.lastValidFrameElapsedMs,
                nowElapsedMs = SystemClock.elapsedRealtime()
            )
            when (outcome) {
                UvcWatchdogOutcome.FirstFrameTimeout -> {
                    Log.w(TAG, "Timed out waiting for first valid UVC frame (gen=${sessionGeneration.get()})")
                    wantPreview = false
                    closeActiveCameraInternal()
                    setPreviewSurfaceVisible(false)
                    _uvcState.update { current ->
                        current.copy(
                            sessionState = UvcSessionState.ERROR,
                            negotiatedResolution = null,
                            negotiatedTransportFormat = "Not negotiated",
                            frameMetadata = current.frameMetadata.copy(receivedFps = 0.0),
                            isStreamStalled = false,
                            statusMessage = "Timed out waiting for first valid frame",
                            lastError = "Camera opened but delivered no valid frames within ${UvcSessionPolicy.FIRST_FRAME_TIMEOUT_MS / 1000}s."
                        )
                    }
                    return
                }
                is UvcWatchdogOutcome.StreamStalled -> {
                    Log.w(TAG, "UVC stream stalled for ${outcome.timeSinceLastValidMs} ms")
                    wantPreview = false
                    closeActiveCameraInternal()
                    setPreviewSurfaceVisible(false)
                    _uvcState.update { current ->
                        current.copy(
                            sessionState = UvcSessionState.ERROR,
                            negotiatedResolution = null,
                            negotiatedTransportFormat = "Not negotiated",
                            frameMetadata = current.frameMetadata.copy(
                                receivedFps = 0.0,
                                timeSinceLastValidFrameMs = outcome.timeSinceLastValidMs
                            ),
                            isStreamStalled = true,
                            statusMessage = "UVC stream stalled",
                            lastError = "No valid UVC frames received for ${outcome.timeSinceLastValidMs} ms."
                        )
                    }
                    return
                }
                is UvcWatchdogOutcome.Active -> {
                    _uvcState.update { current ->
                        if (current.sessionState != UvcSessionState.STREAMING) return@update current
                        current.copy(
                            frameMetadata = current.frameMetadata.copy(
                                timeSinceLastValidFrameMs = outcome.timeSinceLastValidMs
                            )
                        )
                    }
                }
                UvcWatchdogOutcome.NoOp -> Unit
            }

            if (_uvcState.value.sessionState == UvcSessionState.WAITING_FOR_FIRST_FRAME ||
                _uvcState.value.sessionState == UvcSessionState.STREAMING
            ) {
                mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    /**
     * Per-session raw frame callback bound strictly to [expectedGeneration] captured at open time.
     */
    private inner class SessionPreviewDataCallback(
        private val expectedGeneration: Long
    ) : IPreviewDataCallBack {
        override fun onPreviewData(
            data: ByteArray?,
            width: Int,
            height: Int,
            format: IPreviewDataCallBack.DataFormat
        ) {
            if (!wantPreview || !UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())) {
                return
            }

            val pixelFormat = when (format) {
                IPreviewDataCallBack.DataFormat.NV21 -> UvcDecodedPixelFormat.NV21
                IPreviewDataCallBack.DataFormat.RGBA -> UvcDecodedPixelFormat.RGBA
            }
            val validation = UvcFrameValidator.validate(data, width, height, pixelFormat)
            val nowMs = SystemClock.elapsedRealtime()
            val byteSize = data?.size ?: 0

            if (!validation.isValid) {
                val invalidCount = invalidFrameCounter.incrementAndGet()
                val shouldEmitInvalid = invalidCount == 1L || synchronized(metricsLock) {
                    val elapsed = nowMs - lastUiEmitMs
                    if (elapsed >= UI_THROTTLE_MS) {
                        lastUiEmitMs = nowMs
                        true
                    } else {
                        false
                    }
                }
                if (shouldEmitInvalid) {
                    _uvcState.update { current ->
                        if (!wantPreview || !UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())) {
                            return@update current
                        }
                        current.copy(
                            frameMetadata = current.frameMetadata.copy(
                                invalidFrameCount = invalidCount,
                                lastInvalidFrameReason = validation.failureReason
                            )
                        )
                    }
                }
                return
            }

            val validCount = validFrameCounter.incrementAndGet()
            val invalidCountSnapshot = invalidFrameCounter.get()
            val currentFps: Double
            val shouldEmit: Boolean
            synchronized(metricsLock) {
                if (fpsWindowStartMs == 0L) {
                    fpsWindowStartMs = nowMs
                    fpsWindowFrameCount = 0L
                }
                fpsWindowFrameCount += 1L
                val windowElapsedMs = nowMs - fpsWindowStartMs
                currentFps = if (windowElapsedMs >= 1000L) {
                    val fps = (fpsWindowFrameCount * 1000.0) / windowElapsedMs.toDouble()
                    fpsWindowStartMs = nowMs
                    fpsWindowFrameCount = 0L
                    fps
                } else {
                    _uvcState.value.frameMetadata.receivedFps
                }

                shouldEmit = validCount == 1L || (nowMs - lastUiEmitMs) >= UI_THROTTLE_MS
                if (shouldEmit) {
                    lastUiEmitMs = nowMs
                }
            }

            if (validCount == 1L) {
                mainHandler.post {
                    if (wantPreview && UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())) {
                        setPreviewSurfaceVisible(true)
                    }
                }
            }

            // Deliver every validated active-session frame independently of UI diagnostic throttling
            val activeConsumer = frameConsumer
            if (activeConsumer != null && data != null &&
                wantPreview && UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())
            ) {
                val uvcFrame = UvcCameraFrame(
                    data = data,
                    sessionId = expectedGeneration,
                    width = width,
                    height = height,
                    decodedFormat = pixelFormat,
                    arrivalElapsedMs = nowMs,
                    rotationDegrees = 0,
                    isMirrored = false,
                    reusableBuffers = uvcConversionBuffers
                )
                try {
                    activeConsumer.invoke(uvcFrame)
                } catch (t: Throwable) {
                    uvcFrame.release()
                    Log.w(TAG, "UVC frame consumer rejected frame", t)
                }
            }

            if (shouldEmit) {
                val cameraReq = activeCamera?.getCameraRequest()
                val reportedW = width
                val reportedH = height
                val requestedReqFormat = when (cameraReq?.previewFormat) {
                    CameraRequest.PreviewFormat.FORMAT_YUYV -> "YUYV"
                    CameraRequest.PreviewFormat.FORMAT_MJPEG -> "MJPEG"
                    null -> _uvcState.value.requestedTransportFormat
                }
                _uvcState.update { current ->
                    if (!wantPreview || !UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())) {
                        return@update current
                    }
                    val negRes = UvcResolution(
                        width = cameraReq?.previewWidth?.takeIf { it > 0 } ?: reportedW,
                        height = cameraReq?.previewHeight?.takeIf { it > 0 } ?: reportedH
                    )
                    current.copy(
                        sessionState = UvcSessionState.STREAMING,
                        negotiatedResolution = negRes,
                        negotiatedTransportFormat = "Unconfirmed by CameraUVC (requested $requestedReqFormat)",
                        frameMetadata = UvcFrameMetadata(
                            width = reportedW,
                            height = reportedH,
                            decodedPixelFormat = pixelFormat.label,
                            byteCount = byteSize,
                            ownershipNote =
                                "Per-frame ByteArray copy (${byteSize}B ${pixelFormat.label}) owned by callback; cleared on stop/disconnect.",
                            validFrameCount = validCount,
                            invalidFrameCount = invalidCountSnapshot,
                            receivedFps = currentFps,
                            lastValidFrameElapsedMs = nowMs,
                            timeSinceLastValidFrameMs = 0L,
                            lastInvalidFrameReason = current.frameMetadata.lastInvalidFrameReason
                        ),
                        isStreamStalled = false,
                        statusMessage = "Streaming UVC video (${reportedW}x${reportedH})",
                        lastError = null
                    )
                }
            }
        }
    }

    /**
     * Per-session state callback bound strictly to [expectedGeneration] captured at open time.
     */
    private inner class SessionCameraStateCallback(
        private val expectedGeneration: Long
    ) : ICameraStateCallBack {
        override fun onCameraState(
            self: MultiCameraClient.ICamera,
            code: ICameraStateCallBack.State,
            msg: String?
        ) {
            mainHandler.post {
                if (!UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())) {
                    return@post
                }
                when (code) {
                    ICameraStateCallBack.State.OPENED -> {
                        isOpeningSession = false
                        val req = self.getCameraRequest()
                        val reportedSizes = try {
                            self.getAllPreviewSizes().map { UvcResolution(it.width, it.height) }
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        val capResult = UvcCapabilityResolver.resolve(reportedSizes, pendingResolution)
                        val actualW = req?.previewWidth?.takeIf { it > 0 }
                            ?: capResult.effectiveRequestedResolution.width
                        val actualH = req?.previewHeight?.takeIf { it > 0 }
                            ?: capResult.effectiveRequestedResolution.height
                        val reqFormatStr = when (req?.previewFormat) {
                            CameraRequest.PreviewFormat.FORMAT_YUYV -> "YUYV"
                            CameraRequest.PreviewFormat.FORMAT_MJPEG -> "MJPEG"
                            null -> _uvcState.value.requestedTransportFormat
                        }
                        stateEnteredElapsedMs = SystemClock.elapsedRealtime()
                        _uvcState.update { current ->
                            if (!wantPreview || !UvcSessionPolicy.isGenerationCurrent(expectedGeneration, sessionGeneration.get())) {
                                return@update current
                            }
                            current.copy(
                                sessionState = UvcSessionState.WAITING_FOR_FIRST_FRAME,
                                requestedResolution = if (capResult.requestedWasSupported || reportedSizes.isEmpty()) {
                                    current.requestedResolution
                                } else {
                                    capResult.effectiveRequestedResolution
                                },
                                negotiatedResolution = UvcResolution(actualW, actualH),
                                supportedResolutions = capResult.supportedResolutions,
                                capabilitiesDiscoveredForHardwareKey = current.activeDevice?.hardwareTypeKey,
                                requestedTransportFormat = reqFormatStr,
                                negotiatedTransportFormat = "Unconfirmed by CameraUVC (requested $reqFormatStr)",
                                isStreamStalled = false,
                                statusMessage = if (capResult.requestedWasSupported || reportedSizes.isEmpty()) {
                                    "Camera opened (${actualW}x${actualH}); waiting for first valid frame..."
                                } else {
                                    "Requested ${pendingResolution.sizeKey} unsupported; waiting for frames at ${actualW}x${actualH}..."
                                },
                                lastError = if (!capResult.requestedWasSupported && reportedSizes.isNotEmpty()) {
                                    "Requested ${pendingResolution.sizeKey} is not in supported device sizes."
                                } else {
                                    null
                                }
                            )
                        }
                        scheduleWatchdog()
                    }
                    ICameraStateCallBack.State.CLOSED -> {
                        isOpeningSession = false
                        stopWatchdog()
                        setPreviewSurfaceVisible(false)
                        if (wantPreview) {
                            wantPreview = false
                            _uvcState.update { current ->
                                if (current.sessionState == UvcSessionState.DISCONNECTED ||
                                    current.sessionState == UvcSessionState.ERROR
                                ) {
                                    current
                                } else {
                                    current.copy(
                                        sessionState = UvcSessionState.IDLE,
                                        negotiatedResolution = null,
                                        negotiatedTransportFormat = "Not negotiated",
                                        frameMetadata = UvcFrameMetadata(),
                                        statusMessage = "UVC camera closed"
                                    )
                                }
                            }
                        }
                    }
                    ICameraStateCallBack.State.ERROR -> {
                        isOpeningSession = false
                        stopWatchdog()
                        wantPreview = false
                        closeActiveCameraInternal()
                        setPreviewSurfaceVisible(false)
                        val err = msg ?: "Unknown UVC error"
                        Log.w(TAG, "UVC camera error: $err")
                        _uvcState.update { current ->
                            current.copy(
                                sessionState = UvcSessionState.ERROR,
                                negotiatedResolution = null,
                                negotiatedTransportFormat = "Not negotiated",
                                frameMetadata = UvcFrameMetadata(),
                                isStreamStalled = false,
                                statusMessage = "UVC error",
                                lastError = err
                            )
                        }
                    }
                }
            }
        }
    }

    private val deviceConnectCallback = object : IDeviceConnectCallBack {
        override fun onAttachDev(device: UsbDevice?) {
            val identity = device?.let { toUsbDeviceIdentity(it) }
            Log.d(TAG, "onAttachDev: ${identity?.identityKey}")
            runSerializedOnMain {
                refreshDevicesInternal()
            }
        }

        override fun onDetachDec(device: UsbDevice?) {
            val detachedIdentity = device?.let { toUsbDeviceIdentity(it) }
            Log.d(TAG, "onDetachDec: ${detachedIdentity?.identityKey ?: "null"}")
            runSerializedOnMain {
                val remainingUvc = scanUvcDevicesFromUsbManager().map { it.second }
                val relevant = UvcDeviceSelectionPolicy.isRelevantDetachEvent(
                    trackedDevice = activeDeviceIdentity,
                    detachedDevice = detachedIdentity,
                    remainingUvcDevices = remainingUvc
                )
                if (!relevant) {
                    Log.d(TAG, "Ignoring unrelated USB detach event for ${detachedIdentity?.identityKey}")
                    refreshDevicesInternal()
                    return@runSerializedOnMain
                }

                handleTrackedDeviceDetached(detachedIdentity?.displayName ?: activeDeviceIdentity?.displayName ?: "unknown")
            }
        }

        override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            runSerializedOnMain {
                if (!isMonitoring || device == null || ctrlBlock == null) {
                    safeCloseCtrlBlock(ctrlBlock)
                    return@runSerializedOnMain
                }
                val identity = toUsbDeviceIdentity(device)
                if (!identity.hasVideoClassInterface) {
                    Log.d(TAG, "Ignoring non-UVC UsbControlBlock for ${identity.identityKey}")
                    safeCloseCtrlBlock(ctrlBlock)
                    return@runSerializedOnMain
                }
                val currentTracked = activeDeviceIdentity
                if (currentTracked != null && !identity.sameDeviceNodeAs(currentTracked)) {
                    // Verify tracked device via UsbManager before adopting a different node
                    val selected = findSelectedUvcDevice()
                    if (selected == null || !identity.sameDeviceNodeAs(selected.second)) {
                        Log.d(TAG, "Closing unexpected UsbControlBlock for ${identity.identityKey}")
                        safeCloseCtrlBlock(ctrlBlock)
                        return@runSerializedOnMain
                    }
                }

                replaceActiveCtrlBlock(device, identity, ctrlBlock)
                if (wantPreview) {
                    openUvcPreviewWithCtrlBlock(device, identity, ctrlBlock)
                } else {
                    refreshDevicesInternal()
                }
            }
        }

        override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            val disconnectedIdentity = device?.let { toUsbDeviceIdentity(it) }
            runSerializedOnMain {
                val tracked = activeDeviceIdentity
                if (tracked != null && disconnectedIdentity != null && !tracked.sameDeviceNodeAs(disconnectedIdentity)) {
                    Log.d(TAG, "Ignoring unrelated USB disconnect callback for ${disconnectedIdentity.identityKey}")
                    return@runSerializedOnMain
                }
                val remaining = scanUvcDevicesFromUsbManager().map { it.second }
                if (tracked != null && remaining.none { it.sameDeviceNodeAs(tracked) }) {
                    handleTrackedDeviceDetached(tracked.displayName)
                } else {
                    isOpeningSession = false
                    closeActiveCameraInternal()
                    clearCtrlBlockOnly()
                    setPreviewSurfaceVisible(false)
                    refreshDevicesInternal()
                }
            }
        }

        override fun onCancelDev(device: UsbDevice?) {
            val canceledIdentity = device?.let { toUsbDeviceIdentity(it) }
            runSerializedOnMain {
                if (activeDeviceIdentity != null && canceledIdentity != null &&
                    !activeDeviceIdentity!!.sameDeviceNodeAs(canceledIdentity)
                ) {
                    return@runSerializedOnMain
                }
                Log.w(TAG, "onCancelDev: permission denied or cancelled for ${canceledIdentity?.identityKey}")
                wantPreview = false
                isOpeningSession = false
                clearCtrlBlockOnly()
                setPreviewSurfaceVisible(false)
                _uvcState.update { current ->
                    current.copy(
                        sessionState = UvcSessionState.PERMISSION_REQUIRED,
                        hasUsbPermission = false,
                        statusMessage = "USB permission denied",
                        lastError = "USB host permission was denied or cancelled."
                    )
                }
            }
        }
    }

    override fun createPreviewView(context: Context): View {
        previewTextureView?.surfaceTextureListener = null
        val view = AspectRatioTextureView(context).apply {
            alpha = if (_uvcState.value.sessionState.isLiveVideoActive) 1f else 0f
        }
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                runSerializedOnMain {
                    if (previewTextureView !== view) return@runSerializedOnMain
                    isSurfaceReady = true
                    if (wantPreview && activeCamera?.isCameraOpened() != true && !isOpeningSession) {
                        val selected = findSelectedUvcDevice()
                        val block = activeCtrlBlock
                        if (selected != null && block != null &&
                            activeCtrlBlockDeviceName == selected.second.deviceName &&
                            safeHasUsbPermission(selected.first)
                        ) {
                            openUvcPreviewWithCtrlBlock(selected.first, selected.second, block)
                        }
                    }
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                if (previewTextureView === view) {
                    activeCamera?.setRenderSize(width, height)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                runSerializedOnMain {
                    if (previewTextureView === view) {
                        isSurfaceReady = false
                        isOpeningSession = false
                        if (activeCamera != null) {
                            closeActiveCameraInternal()
                        }
                    }
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        previewTextureView = view
        isSurfaceReady = view.isAvailable
        return view
    }

    override fun detachPreviewView(view: View) {
        runSerializedOnMain {
            if (previewTextureView === view) {
                view.surfaceTextureListener = null
                previewTextureView = null
                isSurfaceReady = false
                if (activeCamera != null) {
                    closeActiveCameraInternal()
                }
            }
        }
    }

    override fun startMonitoring() {
        runSerializedOnMain {
            if (isMonitoring) {
                refreshDevicesInternal()
                return@runSerializedOnMain
            }
            try {
                uvcConversionBuffers.resetForNewSession()
                val client = MultiCameraClient(appContext, deviceConnectCallback)
                client.openDebug(false)
                client.register()
                cameraClient = client
                isMonitoring = true
                refreshDevicesInternal()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed starting MultiCameraClient", t)
                _uvcState.update { current ->
                    current.copy(
                        sessionState = UvcSessionState.ERROR,
                        statusMessage = "UVC initialization failed",
                        lastError = t.localizedMessage ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    override fun stopMonitoring() {
        runSerializedOnMain {
            stopWatchdog()
            wantPreview = false
            isOpeningSession = false
            closeActiveCameraInternal()
            clearCtrlBlockOnly()
            activeDevice = null
            activeDeviceIdentity = null
            previewTextureView?.surfaceTextureListener = null
            previewTextureView = null
            isSurfaceReady = false
            try {
                // Unregister without USBMonitor.destroy(), because USBMonitor is a process
                // singleton whose destroy() permanently disables subsequent monitor creation.
                cameraClient?.unRegister()
            } catch (t: Throwable) {
                Log.w(TAG, "Error unregistering MultiCameraClient", t)
            } finally {
                cameraClient = null
                isMonitoring = false
            }
            resetFrameCounters()
            uvcConversionBuffers.release()
            _uvcState.value = UvcDiagnosticState(
                isSupportedInBuild = true,
                sessionState = UvcSessionState.IDLE,
                statusMessage = "UVC monitor stopped"
            )
        }
    }

    override fun setFrameConsumer(consumer: ((CameraFrame) -> Unit)?) {
        frameConsumer = consumer
    }

    override fun refreshDevices() {
        runSerializedOnMain {
            refreshDevicesInternal()
        }
    }

    override fun selectUvcDevice(deviceName: String) {
        runSerializedOnMain {
            val allPairs = scanUvcDevicesFromUsbManager()
            val match = allPairs.firstOrNull { it.second.deviceName == deviceName }
            if (match == null) {
                refreshDevicesInternal()
                return@runSerializedOnMain
            }
            val (device, identity) = match
            if (activeDeviceIdentity?.sameDeviceNodeAs(identity) == true) {
                return@runSerializedOnMain
            }
            val wasWantPreview = wantPreview || _uvcState.value.sessionState.isConnectingOrActive
            stopWatchdog()
            wantPreview = false
            isOpeningSession = false
            closeActiveCameraInternal()
            clearCtrlBlockOnly()
            resetFrameCounters()
            setPreviewSurfaceVisible(false)
            activeDevice = device
            activeDeviceIdentity = identity
            val hasPerm = safeHasUsbPermission(device)
            _uvcState.update { current ->
                UvcSessionPolicy.applyDeviceRefresh(
                    current = current.copy(sessionState = UvcSessionState.IDLE),
                    detectedDevice = identity,
                    availableDevices = allPairs.map { it.second },
                    hasUsbPermission = hasPerm,
                    hasCameraPermission = hasCameraPermission()
                )
            }
            if (wasWantPreview) {
                startPreviewInternal(pendingResolution)
            }
        }
    }

    override fun setRequestedResolution(resolution: UvcResolution) {
        if (resolution.width <= 0 || resolution.height <= 0) return
        runSerializedOnMain {
            pendingResolution = resolution
            _uvcState.update { it.copy(requestedResolution = resolution) }
        }
    }

    override fun requestUsbPermission(): Boolean {
        val selected = findSelectedUvcDevice()
        if (selected == null) {
            runSerializedOnMain {
                _uvcState.update { current ->
                    current.copy(
                        sessionState = UvcSessionState.DISCONNECTED,
                        activeDevice = null,
                        hasUsbPermission = false,
                        statusMessage = "No UVC webcam attached",
                        lastError = "Connect the USB webcam over OTG before requesting UVC permission."
                    )
                }
            }
            return false
        }
        val (device, identity) = selected
        if (!isMonitoring) startMonitoring()
        val client = cameraClient ?: return false

        runSerializedOnMain {
            activeDevice = device
            activeDeviceIdentity = identity
            clearStaleCtrlBlockIfDifferentNode(identity.deviceName)
            _uvcState.update { current ->
                current.copy(
                    sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                    activeDevice = identity,
                    statusMessage = "Requesting USB permission for ${identity.displayName}...",
                    lastError = null
                )
            }
        }
        return try {
            client.requestPermission(device)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed requesting UVC USB permission", t)
            runSerializedOnMain {
                _uvcState.update { current ->
                    current.copy(
                        sessionState = UvcSessionState.ERROR,
                        statusMessage = "USB permission request failed",
                        lastError = t.localizedMessage ?: t.javaClass.simpleName
                    )
                }
            }
            false
        }
    }

    override fun selectResolution(resolution: UvcResolution) {
        runSerializedOnMain {
            val current = _uvcState.value
            if (current.supportedResolutions.isNotEmpty() &&
                current.supportedResolutions.none { it.width == resolution.width && it.height == resolution.height }
            ) {
                _uvcState.update { state ->
                    state.copy(
                        lastError = "Resolution ${resolution.sizeKey} is not supported by ${state.activeDevice?.displayName ?: "this webcam"}."
                    )
                }
                return@runSerializedOnMain
            }
            if (pendingResolution == resolution && current.sessionState.isConnectingOrActive) {
                return@runSerializedOnMain
            }
            startPreviewInternal(resolution)
        }
    }

    override fun startPreview(requestedResolution: UvcResolution) {
        runSerializedOnMain {
            startPreviewInternal(requestedResolution)
        }
    }

    override fun retryConnection() {
        runSerializedOnMain {
            refreshDevicesInternal()
            startPreviewInternal(pendingResolution)
        }
    }

    override fun stopPreview() {
        runSerializedOnMain {
            stopWatchdog()
            wantPreview = false
            isOpeningSession = false
            closeActiveCameraInternal()
            resetFrameCounters()
            setPreviewSurfaceVisible(false)
            val allPairs = scanUvcDevicesFromUsbManager()
            val available = allPairs.map { it.second }
            val selected = selectFromPairs(allPairs)
            val hasPerm = selected?.first?.let { safeHasUsbPermission(it) } ?: false
            _uvcState.update { current ->
                UvcSessionPolicy.applyDeviceRefresh(
                    current = current.copy(
                        sessionState = if (selected == null) UvcSessionState.IDLE else current.sessionState,
                        negotiatedResolution = null,
                        negotiatedTransportFormat = "Not negotiated",
                        frameMetadata = UvcFrameMetadata(),
                        isStreamStalled = false,
                        lastError = null
                    ),
                    detectedDevice = selected?.second,
                    availableDevices = available,
                    hasUsbPermission = hasPerm,
                    hasCameraPermission = hasCameraPermission()
                ).let { updated ->
                    if (selected != null) {
                        updated.copy(statusMessage = "UVC preview stopped (${selected.second.displayName} ready)")
                    } else {
                        updated.copy(statusMessage = "UVC preview stopped")
                    }
                }
            }
        }
    }

    private fun startPreviewInternal(requestedResolution: UvcResolution) {
        if (!hasCameraPermission()) {
            _uvcState.update { current ->
                current.copy(
                    sessionState = UvcSessionState.ERROR,
                    statusMessage = "CAMERA permission required",
                    lastError = "Grant Android CAMERA permission before opening UVC camera (required on Android 10+)."
                )
            }
            return
        }
        if (!isMonitoring) {
            try {
                uvcConversionBuffers.resetForNewSession()
                val client = MultiCameraClient(appContext, deviceConnectCallback)
                client.openDebug(false)
                client.register()
                cameraClient = client
                isMonitoring = true
            } catch (t: Throwable) {
                _uvcState.update { current ->
                    current.copy(
                        sessionState = UvcSessionState.ERROR,
                        statusMessage = "UVC initialization failed",
                        lastError = t.localizedMessage ?: t.javaClass.simpleName
                    )
                }
                return
            }
        }

        val current = _uvcState.value
        if (current.supportedResolutions.isNotEmpty() &&
            current.supportedResolutions.none {
                it.width == requestedResolution.width && it.height == requestedResolution.height
            }
        ) {
            _uvcState.update { state ->
                state.copy(
                    sessionState = UvcSessionState.ERROR,
                    statusMessage = "Unsupported resolution requested",
                    lastError = "Resolution ${requestedResolution.sizeKey} is not supported by ${state.activeDevice?.displayName ?: "this webcam"}."
                )
            }
            return
        }

        val selected = findSelectedUvcDevice()
        if (selected == null) {
            wantPreview = false
            isOpeningSession = false
            clearCtrlBlockOnly()
            setPreviewSurfaceVisible(false)
            _uvcState.update { state ->
                state.copy(
                    sessionState = UvcSessionState.DISCONNECTED,
                    activeDevice = null,
                    hasUsbPermission = false,
                    negotiatedResolution = null,
                    negotiatedTransportFormat = "Not negotiated",
                    frameMetadata = UvcFrameMetadata(),
                    statusMessage = "No UVC webcam attached",
                    lastError = "No USB Video Class (UVC) camera found in UsbManager."
                )
            }
            return
        }

        val (device, identity) = selected
        val sameRunningTarget = activeCamera?.isCameraOpened() == true &&
            identity.sameDeviceNodeAs(activeDeviceIdentity) &&
            pendingResolution == requestedResolution &&
            (current.sessionState == UvcSessionState.STREAMING ||
                current.sessionState == UvcSessionState.WAITING_FOR_FIRST_FRAME)
        if (sameRunningTarget || (isOpeningSession && identity.sameDeviceNodeAs(activeDeviceIdentity) && pendingResolution == requestedResolution)) {
            Log.d(TAG, "Ignoring duplicate UVC open request for ${identity.identityKey} @ ${requestedResolution.sizeKey}")
            return
        }

        pendingResolution = requestedResolution
        activeDevice = device
        activeDeviceIdentity = identity
        clearStaleCtrlBlockIfDifferentNode(identity.deviceName)
        wantPreview = true
        resetFrameCounters()

        val hasOsPerm = safeHasUsbPermission(device)
        val block = activeCtrlBlock
        if (hasOsPerm && block != null && activeCtrlBlockDeviceName == identity.deviceName) {
            openUvcPreviewWithCtrlBlock(device, identity, block)
        } else {
            // Close any previous camera before waiting for fresh UsbControlBlock
            closeActiveCameraInternal()
            setPreviewSurfaceVisible(false)
            _uvcState.update { state ->
                state.copy(
                    sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                    activeDevice = identity,
                    hasUsbPermission = hasOsPerm,
                    requestedResolution = requestedResolution,
                    negotiatedResolution = null,
                    negotiatedTransportFormat = "Not negotiated",
                    isStreamStalled = false,
                    statusMessage = "Waiting for USB permission (${identity.displayName})...",
                    lastError = null
                )
            }
            val requested = try {
                cameraClient?.requestPermission(device) ?: false
            } catch (t: Throwable) {
                Log.w(TAG, "Error calling cameraClient.requestPermission", t)
                false
            }
            if (!requested) {
                wantPreview = false
                _uvcState.update { state ->
                    state.copy(
                        sessionState = UvcSessionState.ERROR,
                        statusMessage = "Failed to request USB permission",
                        lastError = "USBMonitor is not registered."
                    )
                }
            }
        }
    }

    private fun openUvcPreviewWithCtrlBlock(
        device: UsbDevice,
        identity: UvcUsbDeviceIdentity,
        ctrlBlock: USBMonitor.UsbControlBlock
    ) {
        val texView = previewTextureView
        if (texView == null || !texView.isAvailable || !isSurfaceReady) {
            _uvcState.update { current ->
                current.copy(
                    sessionState = UvcSessionState.CONNECTING,
                    activeDevice = identity,
                    hasUsbPermission = true,
                    requestedResolution = pendingResolution,
                    statusMessage = "Waiting for UVC preview surface...",
                    lastError = null
                )
            }
            return
        }

        if (!safeHasUsbPermission(device)) {
            clearCtrlBlockOnly()
            _uvcState.update { current ->
                current.copy(
                    sessionState = UvcSessionState.PERMISSION_REQUIRED,
                    activeDevice = identity,
                    hasUsbPermission = false,
                    statusMessage = "USB permission required for ${identity.displayName}",
                    lastError = "USB host permission is no longer granted."
                )
            }
            return
        }

        closeActiveCameraInternal()
        setPreviewSurfaceVisible(false)
        resetFrameCounters()
        isOpeningSession = true
        val newGen = sessionGeneration.incrementAndGet()
        stateEnteredElapsedMs = SystemClock.elapsedRealtime()

        try {
            val request = CameraRequest.Builder()
                .setPreviewWidth(pendingResolution.width)
                .setPreviewHeight(pendingResolution.height)
                .setRenderMode(CameraRequest.RenderMode.NORMAL)
                .setDefaultRotateType(RotateType.ANGLE_0)
                .setAudioSource(CameraRequest.AudioSource.NONE)
                .setPreviewFormat(CameraRequest.PreviewFormat.FORMAT_MJPEG)
                .setAspectRatioShow(true)
                .setRawPreviewData(true)
                .setCaptureRawImage(false)
                .create()

            val stateCb = SessionCameraStateCallback(newGen)
            val dataCb = SessionPreviewDataCallback(newGen)

            val camera = CameraUVC(appContext, device).apply {
                setUsbControlBlock(ctrlBlock)
                setCameraStateCallBack(stateCb)
                addPreviewDataCallBack(dataCb)
            }
            activeCamera = camera
            activeStateCallback = stateCb
            activePreviewCallback = dataCb

            _uvcState.update { current ->
                current.copy(
                    sessionState = UvcSessionState.CONNECTING,
                    sessionGeneration = newGen,
                    activeDevice = identity,
                    hasUsbPermission = true,
                    requestedResolution = pendingResolution,
                    negotiatedResolution = null,
                    requestedTransportFormat = "MJPEG",
                    negotiatedTransportFormat = "Not negotiated",
                    frameMetadata = UvcFrameMetadata(),
                    isStreamStalled = false,
                    statusMessage = "Opening UVC stream (${pendingResolution.sizeKey} MJPEG)...",
                    lastError = null
                )
            }
            camera.openCamera(texView, request)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed opening UVC camera", t)
            isOpeningSession = false
            wantPreview = false
            closeActiveCameraInternal()
            setPreviewSurfaceVisible(false)
            _uvcState.update { current ->
                current.copy(
                    sessionState = UvcSessionState.ERROR,
                    negotiatedResolution = null,
                    negotiatedTransportFormat = "Not negotiated",
                    statusMessage = "Failed opening UVC stream",
                    lastError = t.localizedMessage ?: t.javaClass.simpleName
                )
            }
        }
    }

    private fun refreshDevicesInternal() {
        val allPairs = scanUvcDevicesFromUsbManager()
        val available = allPairs.map { it.second }
        val selected = selectFromPairs(allPairs)
        if (selected == null) {
            if (activeDevice != null || wantPreview || _uvcState.value.sessionState.isConnectingOrActive) {
                handleTrackedDeviceDetached(activeDeviceIdentity?.displayName ?: "unknown")
                return
            }
            clearCtrlBlockOnly()
            activeDevice = null
            activeDeviceIdentity = null
            _uvcState.update { current ->
                UvcSessionPolicy.applyDeviceRefresh(
                    current = current,
                    detectedDevice = null,
                    availableDevices = available,
                    hasUsbPermission = false,
                    hasCameraPermission = hasCameraPermission()
                )
            }
            return
        }

        val (device, identity) = selected
        val previousIdentity = activeDeviceIdentity
        activeDevice = device
        activeDeviceIdentity = identity
        if (previousIdentity != null && !identity.sameDeviceNodeAs(previousIdentity)) {
            clearCtrlBlockOnly()
        }
        val hasPerm = safeHasUsbPermission(device)
        if (!hasPerm) {
            clearCtrlBlockOnly()
        }
        _uvcState.update { current ->
            UvcSessionPolicy.applyDeviceRefresh(
                current = current,
                detectedDevice = identity,
                availableDevices = available,
                hasUsbPermission = hasPerm,
                hasCameraPermission = hasCameraPermission()
            )
        }
    }

    private fun handleTrackedDeviceDetached(label: String) {
        val remaining = scanUvcDevicesFromUsbManager().map { it.second }
        stopWatchdog()
        wantPreview = false
        isOpeningSession = false
        closeActiveCameraInternal()
        clearCtrlBlockOnly()
        activeDevice = null
        activeDeviceIdentity = null
        resetFrameCounters()
        setPreviewSurfaceVisible(false)
        _uvcState.update { current ->
            current.copy(
                sessionState = UvcSessionState.DISCONNECTED,
                activeDevice = null,
                availableDevices = remaining,
                hasUsbPermission = false,
                negotiatedResolution = null,
                negotiatedTransportFormat = "Not negotiated",
                frameMetadata = UvcFrameMetadata(),
                isStreamStalled = false,
                statusMessage = "USB webcam disconnected",
                lastError = "USB webcam detached ($label)"
            )
        }
    }

    private fun closeActiveCameraInternal() {
        stopWatchdog()
        sessionGeneration.incrementAndGet()
        val cam = activeCamera
        val dataCb = activePreviewCallback
        activeCamera = null
        activePreviewCallback = null
        activeStateCallback = null
        if (cam != null) {
            try {
                if (dataCb != null) {
                    cam.removePreviewDataCallBack(dataCb)
                }
                cam.setCameraStateCallBack(null)
                cam.closeCamera()
            } catch (t: Throwable) {
                Log.w(TAG, "Error closing UVC camera", t)
            }
        }
    }

    private fun replaceActiveCtrlBlock(
        device: UsbDevice,
        identity: UvcUsbDeviceIdentity,
        ctrlBlock: USBMonitor.UsbControlBlock
    ) {
        val old = activeCtrlBlock
        if (old != null && old !== ctrlBlock) {
            safeCloseCtrlBlock(old)
        }
        activeDevice = device
        activeDeviceIdentity = identity
        activeCtrlBlock = ctrlBlock
        activeCtrlBlockDeviceName = identity.deviceName
    }

    private fun clearStaleCtrlBlockIfDifferentNode(deviceName: String) {
        if (activeCtrlBlockDeviceName != null && activeCtrlBlockDeviceName != deviceName) {
            clearCtrlBlockOnly()
        }
    }

    private fun clearCtrlBlockOnly() {
        safeCloseCtrlBlock(activeCtrlBlock)
        activeCtrlBlock = null
        activeCtrlBlockDeviceName = null
    }

    private fun safeCloseCtrlBlock(block: USBMonitor.UsbControlBlock?) {
        if (block == null) return
        try {
            block.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing UsbControlBlock", t)
        }
    }

    private fun scanUvcDevicesFromUsbManager(): List<Pair<UsbDevice, UvcUsbDeviceIdentity>> {
        val map = try {
            usbManager?.deviceList
        } catch (_: Throwable) {
            null
        } ?: return emptyList()

        return map.values.mapNotNull { dev ->
            val id = toUsbDeviceIdentity(dev)
            if (id.hasVideoClassInterface) dev to id else null
        }
    }

    private fun findSelectedUvcDevice(): Pair<UsbDevice, UvcUsbDeviceIdentity>? {
        return selectFromPairs(scanUvcDevicesFromUsbManager())
    }

    private fun selectFromPairs(
        pairs: List<Pair<UsbDevice, UvcUsbDeviceIdentity>>
    ): Pair<UsbDevice, UvcUsbDeviceIdentity>? {
        if (pairs.isEmpty()) return null
        val preferred = UvcDeviceSelectionPolicy.selectPreferredUvcDevice(
            candidates = pairs.map { it.second },
            preferredDeviceName = activeDeviceIdentity?.deviceName
        ) ?: return null
        return pairs.firstOrNull { it.second.sameDeviceNodeAs(preferred) } ?: pairs.firstOrNull()
    }

    private fun toUsbDeviceIdentity(device: UsbDevice): UvcUsbDeviceIdentity {
        var hasVideo = false
        var hasAudio = false
        try {
            val devClass = device.deviceClass
            if (devClass == UsbConstants.USB_CLASS_VIDEO) hasVideo = true
            if (devClass == UsbConstants.USB_CLASS_AUDIO) hasAudio = true
            val count = device.interfaceCount
            for (i in 0 until count) {
                val ifaceClass = try {
                    device.getInterface(i).interfaceClass
                } catch (_: Throwable) {
                    -1
                }
                if (ifaceClass == UsbConstants.USB_CLASS_VIDEO) hasVideo = true
                if (ifaceClass == UsbConstants.USB_CLASS_AUDIO) hasAudio = true
            }
        } catch (_: Throwable) {
            // Preserve partial fields safely
        }
        val devName = try {
            device.deviceName
        } catch (_: Throwable) {
            "unknown"
        }
        val product = try {
            device.productName
        } catch (_: Throwable) {
            null
        }
        val vid = try {
            device.vendorId
        } catch (_: Throwable) {
            0
        }
        val pid = try {
            device.productId
        } catch (_: Throwable) {
            0
        }
        return UvcUsbDeviceIdentity(
            deviceName = devName,
            productName = product,
            vendorId = vid,
            productId = pid,
            hasVideoClassInterface = hasVideo,
            hasAudioClassInterface = hasAudio
        )
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun safeHasUsbPermission(device: UsbDevice?): Boolean {
        device ?: return false
        return try {
            usbManager?.hasPermission(device) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resetFrameCounters() {
        validFrameCounter.set(0L)
        invalidFrameCounter.set(0L)
        synchronized(metricsLock) {
            fpsWindowStartMs = 0L
            fpsWindowFrameCount = 0L
            lastUiEmitMs = 0L
        }
    }

    private fun scheduleWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun stopWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable)
    }

    private fun setPreviewSurfaceVisible(visible: Boolean) {
        val view = previewTextureView ?: return
        val targetAlpha = if (visible) 1f else 0f
        if (Looper.myLooper() == Looper.getMainLooper()) {
            view.alpha = targetAlpha
        } else {
            mainHandler.post { previewTextureView?.alpha = targetAlpha }
        }
    }

    private inline fun runSerializedOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    companion object {
        private const val TAG = "AndroidUvcBackend"
        private const val UI_THROTTLE_MS = 250L
        private const val WATCHDOG_INTERVAL_MS = 500L
    }
}
