package com.bibin.visioneye.camera.uvc

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import com.bibin.visioneye.camera.frame.UvcFrameAdaptationResult
import com.bibin.visioneye.camera.frame.UvcFrameAdapter
import com.bibin.visioneye.camera.frame.UvcRawPixelFormat
import com.bibin.visioneye.camera.frame.VisionFrame
import com.bibin.visioneye.camera.usb.UsbDiagnosticsMonitor
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IDeviceConnectCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.ausbc.render.env.RotateType
import com.jiangdg.ausbc.widget.AspectRatioTextureView
import com.jiangdg.usb.DeviceFilter
import com.jiangdg.usb.USBMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

fun createPlatformDirectUvcBridge(context: Context): DirectUvcBridge {
    return AndroidUvcPreviewBackend(context)
}

/**
 * Debug-only UVC feasibility backend built on com.github.ernestp.AndroidUSBCamera:libausbc:3.6.0.
 *
 * Isolates UVC acquisition, keeps phone/CameraX pipelines untouched, disables microphone capture
 * ([CameraRequest.AudioSource.NONE]), requests 640x480 MJPEG by default, and surfaces raw NV21
 * preview callback metadata directly for diagnostic verification.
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
    private var activeDevice: UsbDevice? = null
    private var activeCtrlBlock: USBMonitor.UsbControlBlock? = null
    private var previewTextureView: AspectRatioTextureView? = null

    /**
     * Application-owned registration lifecycle state for [cameraClient].
     * MultiCameraClient.isMonitorRegistered() is private in libausbc 3.6.0, so this tracks
     * VisionEye's register/unRegister lifecycle on [registeredClientRef] rather than
     * independently inspecting internal USBMonitor singleton state.
     */
    @Volatile
    private var isClientMonitorRegistered = false

    @Volatile
    private var registeredClientRef: MultiCameraClient? = null

    @Volatile
    private var hasAppliedGenericUvcFilter = false

    private val genericUvcDeviceFilter: DeviceFilter by lazy {
        DeviceFilter(-1, -1, UsbConstants.USB_CLASS_VIDEO, -1, -1, null, null, null)
    }

    @Volatile
    private var isMonitoring = false

    @Volatile
    private var isSystemUsbReceiverRegistered = false

    @Volatile
    private var isSurfaceReady = false

    @Volatile
    private var wantPreview = false

    @Volatile
    private var pendingResolution = UvcRequestedResolution.VGA_640X480

    @Volatile
    private var frameSink: DirectUvcFrameSink? = null

    private var permissionTimeoutRunnable: Runnable? = null

    private val systemUsbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val eventMsg = "System USB attached: ${describeDeviceForLog(device)}"
                    Log.i(TAG, eventMsg)
                    _uvcState.value = _uvcState.value.copy(lastAttachDetachEvent = eventMsg)
                    refreshDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val eventMsg = "System USB detached: ${describeDeviceForLog(device)}"
                    Log.w(TAG, eventMsg)
                    _uvcState.value = _uvcState.value.copy(lastAttachDetachEvent = eventMsg)
                    handleUsbDeviceDetached(device)
                }
            }
        }
    }

    private data class PendingUvcFrame(
        val frame: VisionFrame,
        val sessionGeneration: Long
    )

    private val activeSessionGeneration = AtomicLong(0L)
    private val pendingFrameSlot = AtomicReference<PendingUvcFrame?>(null)
    private val drainScheduled = AtomicBoolean(false)
    private val executorLock = Any()
    private var deliveryExecutor: ExecutorService? = null

    private val receivedFrameCounter = AtomicLong(0L)
    private val rawCallbackCounter = AtomicLong(0L)
    private val validVisionFrameCounter = AtomicLong(0L)
    private val rejectedOrDroppedCounter = AtomicLong(0L)
    @Volatile
    private var lastFrameErrorMessage: String? = null
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrameCount = 0L
    private var lastUiEmitMs = 0L

    private val previewDataCallback = object : IPreviewDataCallBack {
        override fun onPreviewData(
            data: ByteArray?,
            width: Int,
            height: Int,
            format: IPreviewDataCallBack.DataFormat
        ) {
            val rawCount = rawCallbackCounter.incrementAndGet()
            val sessionGen = activeSessionGeneration.get()
            val rawFormat = when (format) {
                IPreviewDataCallBack.DataFormat.NV21 -> UvcRawPixelFormat.NV21
                IPreviewDataCallBack.DataFormat.RGBA -> UvcRawPixelFormat.RGBA
            }

            if (!wantPreview) {
                rejectedOrDroppedCounter.incrementAndGet()
                return
            }

            val totalCount = receivedFrameCounter.incrementAndGet()
            val nowMs = SystemClock.elapsedRealtime()
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val nowWallMs = System.currentTimeMillis()
            val byteSize = data?.size ?: 0

            if (fpsWindowStartMs == 0L) {
                fpsWindowStartMs = nowMs
                fpsWindowFrameCount = 0L
            }
            fpsWindowFrameCount += 1L
            val windowElapsedMs = nowMs - fpsWindowStartMs
            val currentFps = if (windowElapsedMs >= 1000L) {
                val fps = (fpsWindowFrameCount * 1000.0) / windowElapsedMs.toDouble()
                fpsWindowStartMs = nowMs
                fpsWindowFrameCount = 0L
                fps
            } else {
                _uvcState.value.frameMetadata.receivedFps
            }

            val deviceId = activeDevice?.deviceName
            val adaptation = UvcFrameAdapter.adapt(
                data = data,
                width = width,
                height = height,
                format = rawFormat,
                deviceId = deviceId,
                rotationDegrees = 0,
                timestampNs = nowNs
            )

            val deliveryState: UvcFrameDeliveryState
            when (adaptation) {
                is UvcFrameAdaptationResult.Accepted -> {
                    validVisionFrameCounter.incrementAndGet()
                    lastFrameErrorMessage = null
                    val currentSink = frameSink
                    if (currentSink == null) {
                        adaptation.frame.close()
                        rejectedOrDroppedCounter.incrementAndGet()
                        deliveryState = UvcFrameDeliveryState.READY
                    } else {
                        val replaced = pendingFrameSlot.getAndSet(
                            PendingUvcFrame(
                                frame = adaptation.frame,
                                sessionGeneration = sessionGen
                            )
                        )
                        if (replaced != null) {
                            replaced.frame.close()
                            rejectedOrDroppedCounter.incrementAndGet()
                        }
                        scheduleDeliveryDrain()
                        deliveryState = UvcFrameDeliveryState.DELIVERING
                    }
                }
                is UvcFrameAdaptationResult.Rejected -> {
                    rejectedOrDroppedCounter.incrementAndGet()
                    val isNewReason = lastFrameErrorMessage != adaptation.reason
                    lastFrameErrorMessage = adaptation.reason
                    deliveryState = UvcFrameDeliveryState.ERROR
                    if (isNewReason) {
                        Log.w(TAG, "Rejected UVC frame: ${adaptation.reason}")
                    }
                }
            }

            val shouldEmit = totalCount == 1L || (nowMs - lastUiEmitMs) >= 250L
            if (shouldEmit) {
                lastUiEmitMs = nowMs
                val cameraReq = activeCamera?.getCameraRequest()
                val actualW = cameraReq?.previewWidth?.takeIf { it > 0 } ?: width
                val actualH = cameraReq?.previewHeight?.takeIf { it > 0 } ?: height
                val transportFormat = when (cameraReq?.previewFormat) {
                    CameraRequest.PreviewFormat.FORMAT_YUYV -> "YUYV"
                    CameraRequest.PreviewFormat.FORMAT_MJPEG -> "MJPEG"
                    null -> "Unknown"
                }
                val negotiatedFormat = if (transportFormat == "Unknown") {
                    rawFormat.label
                } else {
                    "$transportFormat -> ${rawFormat.label}"
                }
                _uvcState.value = _uvcState.value.copy(
                    sessionState = UvcSessionState.STREAMING,
                    negotiatedWidth = actualW,
                    negotiatedHeight = actualH,
                    negotiatedFormatLabel = negotiatedFormat,
                    frameMetadata = UvcFrameMetadata(
                        width = width,
                        height = height,
                        formatLabel = rawFormat.label,
                        transportFormatLabel = transportFormat,
                        byteCount = byteSize,
                        receivedFrameCount = totalCount,
                        rawCallbackCount = rawCount,
                        validVisionFrameCount = validVisionFrameCounter.get(),
                        rejectedOrDroppedFrameCount = rejectedOrDroppedCounter.get(),
                        receivedFps = currentFps,
                        lastFrameTimestampMs = nowWallMs,
                        lastFrameError = lastFrameErrorMessage,
                        deliverySessionState = deliveryState
                    ),
                    statusMessage = "Streaming UVC frames",
                    lastError = null
                )
            }
        }
    }

    private val cameraStateCallback = object : ICameraStateCallBack {
        override fun onCameraState(
            self: MultiCameraClient.ICamera,
            code: ICameraStateCallBack.State,
            msg: String?
        ) {
            mainHandler.post {
                if (self !== activeCamera && code != ICameraStateCallBack.State.CLOSED) {
                    return@post
                }
                when (code) {
                    ICameraStateCallBack.State.OPENED -> {
                        val req = self.getCameraRequest()
                        val sizes = try {
                            self.getAllPreviewSizes().map { "${it.width}x${it.height}" }.distinct()
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        val formatStr = when (req?.previewFormat) {
                            CameraRequest.PreviewFormat.FORMAT_YUYV -> "YUYV"
                            CameraRequest.PreviewFormat.FORMAT_MJPEG -> "MJPEG"
                            null -> "Unknown"
                        }
                        Log.i(
                            TAG,
                            "CameraUVC OPENED (${req?.previewWidth ?: 0}x${req?.previewHeight ?: 0} $formatStr, " +
                                "supportedSizes=${sizes.size}, sessionGen=${activeSessionGeneration.get()})"
                        )
                        _uvcState.value = _uvcState.value.copy(
                            sessionState = UvcSessionState.STREAMING,
                            negotiatedWidth = req?.previewWidth ?: pendingResolution.width,
                            negotiatedHeight = req?.previewHeight ?: pendingResolution.height,
                            negotiatedFormatLabel = formatStr,
                            supportedPreviewSizes = sizes,
                            activeSessionGeneration = activeSessionGeneration.get(),
                            statusMessage = "UVC camera opened (${req?.previewWidth ?: 0}x${req?.previewHeight ?: 0} $formatStr)",
                            lastError = null
                        )
                    }
                    ICameraStateCallBack.State.CLOSED -> {
                        Log.i(TAG, "CameraUVC CLOSED (sessionGen=${activeSessionGeneration.get()})")
                        if (_uvcState.value.sessionState != UvcSessionState.DISCONNECTED &&
                            _uvcState.value.sessionState != UvcSessionState.ERROR
                        ) {
                            _uvcState.value = _uvcState.value.copy(
                                sessionState = UvcSessionState.IDLE,
                                statusMessage = "UVC camera closed"
                            )
                        }
                    }
                    ICameraStateCallBack.State.ERROR -> {
                        val err = msg ?: "Unknown UVC error"
                        Log.w(TAG, "CameraUVC ERROR: $err (sessionGen=${activeSessionGeneration.get()})")
                        wantPreview = false
                        cancelPermissionTimeout()
                        invalidatePendingSessionFrames(countAsDropped = true)
                        _uvcState.value = _uvcState.value.copy(
                            sessionState = UvcSessionState.ERROR,
                            frameMetadata = _uvcState.value.frameMetadata.copy(
                                deliverySessionState = UvcFrameDeliveryState.ERROR,
                                lastFrameError = err
                            ),
                            statusMessage = "UVC error",
                            lastError = err
                        )
                    }
                }
            }
        }
    }

    private val deviceConnectCallback = object : IDeviceConnectCallBack {
        override fun onAttachDev(device: UsbDevice?) {
            val eventMsg = "Library onAttachDev: ${describeDeviceForLog(device)}"
            Log.i(TAG, eventMsg)
            mainHandler.post {
                _uvcState.value = _uvcState.value.copy(lastAttachDetachEvent = eventMsg)
                refreshDevices()
            }
        }

        override fun onDetachDec(device: UsbDevice?) {
            val eventMsg = "Library onDetachDec: ${describeDeviceForLog(device)}"
            Log.w(TAG, eventMsg)
            mainHandler.post {
                _uvcState.value = _uvcState.value.copy(lastAttachDetachEvent = eventMsg)
                handleUsbDeviceDetached(device)
            }
        }

        override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            Log.i(TAG, "Library onConnectDev: ${describeDeviceForLog(device)}, hasCtrlBlock=${ctrlBlock != null}")
            if (device == null || ctrlBlock == null) return
            mainHandler.post {
                cancelPermissionTimeout()
                if (activeCtrlBlock != null && activeCtrlBlock !== ctrlBlock) {
                    closeActiveControlBlock("replaced by new onConnectDev")
                }
                activeDevice = device
                activeCtrlBlock = ctrlBlock
                syncDeviceSnapshot(
                    device = device,
                    hasPerm = true,
                    androidUvcCount = scanAndroidUvcDevices().size,
                    libraryDevices = getLibraryUvcDevices()
                )
                if (wantPreview) {
                    openUvcPreviewWithCtrlBlock(device, ctrlBlock)
                }
            }
        }

        override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            Log.i(TAG, "Library onDisConnectDec: ${describeDeviceForLog(device)}")
            mainHandler.post {
                invalidatePendingSessionFrames(countAsDropped = true)
                closeActiveCameraInternal()
                closeActiveControlBlock("onDisConnectDec")
            }
        }

        override fun onCancelDev(device: UsbDevice?) {
            Log.w(TAG, "Library onCancelDev: permission denied/cancelled for ${describeDeviceForLog(device)}")
            mainHandler.post {
                cancelPermissionTimeout()
                wantPreview = false
                invalidatePendingSessionFrames(countAsDropped = true)
                closeActiveControlBlock("permission denied/cancelled")
                syncDeviceSnapshot(
                    device = device,
                    hasPerm = false,
                    androidUvcCount = scanAndroidUvcDevices().size,
                    libraryDevices = getLibraryUvcDevices()
                )
                _uvcState.value = _uvcState.value.copy(
                    sessionState = UvcSessionState.ERROR,
                    hasUsbPermission = false,
                    frameMetadata = _uvcState.value.frameMetadata.copy(
                        deliverySessionState = UvcFrameDeliveryState.ERROR,
                        lastFrameError = "USB permission denied or cancelled"
                    ),
                    statusMessage = "USB permission denied",
                    lastError = "USB host permission was denied or cancelled by the user."
                )
            }
        }
    }

    override fun createPreviewView(context: Context): View {
        val view = AspectRatioTextureView(context)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                isSurfaceReady = true
                if (wantPreview && activeCamera?.isCameraOpened() != true) {
                    val dev = activeDevice ?: findUvcUsbDevice()
                    val block = activeCtrlBlock
                    if (dev != null && block != null) {
                        openUvcPreviewWithCtrlBlock(dev, block)
                    }
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                activeCamera?.setRenderSize(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                isSurfaceReady = false
                invalidatePendingSessionFrames(countAsDropped = true)
                if (activeCamera?.isCameraOpened() == true) {
                    closeActiveCameraInternal()
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        previewTextureView = view
        isSurfaceReady = view.isAvailable
        return view
    }

    override fun startMonitoring() {
        if (isMonitoring) {
            ensureClientRegisteredAndFiltered()
            refreshDevices()
            return
        }
        try {
            registerSystemUsbReceiver()
            val client = MultiCameraClient(appContext, deviceConnectCallback)
            cameraClient = client
            registeredClientRef = null
            isClientMonitorRegistered = false
            hasAppliedGenericUvcFilter = false

            client.openDebug(false)
            client.register()
            registeredClientRef = client
            isClientMonitorRegistered = true

            // Add generic UVC video interface filter (no hardcoded VID/PID) so composite or
            // per-interface UVC devices (class=0, interfaceClass=14) are always matched.
            client.addDeviceFilters(listOf(genericUvcDeviceFilter))
            hasAppliedGenericUvcFilter = true

            isMonitoring = true
            val reg = isClientMonitorRegisteredForCurrentClient()
            Log.i(TAG, "Started UVC monitoring (appTrackedRegistered=$reg)")
            _uvcState.value = _uvcState.value.copy(isUvcMonitorRegistered = reg)
            refreshDevices()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting MultiCameraClient", t)
            registeredClientRef = null
            isClientMonitorRegistered = false
            hasAppliedGenericUvcFilter = false
            cameraClient = null
            isMonitoring = false
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                isUvcMonitorRegistered = false,
                statusMessage = "UVC initialization failed",
                lastError = t.localizedMessage ?: t.javaClass.simpleName
            )
        }
    }

    override fun stopMonitoring() {
        Log.i(TAG, "Stopping UVC monitoring")
        cancelPermissionTimeout()
        wantPreview = false
        invalidatePendingSessionFrames(countAsDropped = true)
        closeActiveCameraInternal()
        closeActiveControlBlock("stopMonitoring")
        activeDevice = null
        previewTextureView?.surfaceTextureListener = null
        previewTextureView = null
        isSurfaceReady = false
        shutdownDeliveryExecutor()
        unregisterSystemUsbReceiver()
        try {
            val client = cameraClient
            if (client != null && hasAppliedGenericUvcFilter) {
                try {
                    client.removeDeviceFilters(listOf(genericUvcDeviceFilter))
                } catch (t: Throwable) {
                    Log.w(TAG, "Error removing generic UVC device filter", t)
                }
            }
            // Unregister receiver & close USB FD without calling USBMonitor.destroy(),
            // because USBMonitor is a process singleton whose destroy() permanently disables reuse.
            client?.unRegister()
        } catch (t: Throwable) {
            Log.w(TAG, "Error unregistering MultiCameraClient", t)
        } finally {
            registeredClientRef = null
            isClientMonitorRegistered = false
            hasAppliedGenericUvcFilter = false
            cameraClient = null
            isMonitoring = false
        }
        _uvcState.value = UvcDiagnosticState(
            isSupportedInBuild = true,
            sessionState = UvcSessionState.IDLE,
            isUvcMonitorRegistered = false,
            activeSessionGeneration = activeSessionGeneration.get(),
            statusMessage = "UVC monitor stopped"
        )
    }

    override fun refreshDevices() {
        val monitorRegistered = isClientMonitorRegisteredForCurrentClient()
        val androidUvcDevices = scanAndroidUvcDevices()
        val libraryDevices = getLibraryUvcDevices()
        val device = libraryDevices.firstOrNull() ?: androidUvcDevices.firstOrNull()

        Log.i(
            TAG,
            "UVC refresh: monitorRegistered=$monitorRegistered androidUvc=${androidUvcDevices.size} " +
                "libraryUvc=${libraryDevices.size} selected=${describeDeviceForLog(device)}"
        )

        if (device == null) {
            val hadDeviceOrSession = activeDevice != null || activeCtrlBlock != null || wantPreview
            if (hadDeviceOrSession) {
                cancelPermissionTimeout()
                wantPreview = false
                invalidatePendingSessionFrames(countAsDropped = true)
                closeActiveCameraInternal()
                closeActiveControlBlock("no UVC device on refresh")
                activeDevice = null
            }
            val prevState = _uvcState.value.sessionState
            val nextSessionState = if (hadDeviceOrSession &&
                (prevState == UvcSessionState.STREAMING ||
                    prevState == UvcSessionState.CONNECTING ||
                    prevState == UvcSessionState.WAITING_USB_PERMISSION)
            ) {
                UvcSessionState.DISCONNECTED
            } else if (prevState == UvcSessionState.DISCONNECTED || prevState == UvcSessionState.ERROR) {
                UvcSessionState.IDLE
            } else {
                prevState
            }
            _uvcState.value = _uvcState.value.copy(
                sessionState = nextSessionState,
                isUvcMonitorRegistered = monitorRegistered,
                androidUvcDeviceCount = 0,
                libraryDiscoveredDeviceCount = 0,
                libraryDiscoveredDeviceName = null,
                connectedDeviceName = null,
                connectedProductName = null,
                vendorIdHex = null,
                productIdHex = null,
                interfaceClassesSummary = "None",
                hasVideoInterface = false,
                hasAudioInterface = false,
                hasUsbPermission = false,
                activeSessionGeneration = activeSessionGeneration.get(),
                statusMessage = if (hasCameraPermission()) {
                    "No UVC video device attached"
                } else {
                    "CAMERA permission not granted"
                }
            )
            return
        }

        // Clear stale control block if the physical USB bus node changed across replug
        if (activeDevice != null && activeDevice?.deviceName != device.deviceName) {
            Log.i(
                TAG,
                "USB device node changed (${activeDevice?.deviceName} -> ${device.deviceName}); clearing stale UsbControlBlock"
            )
            invalidatePendingSessionFrames(countAsDropped = false)
            closeActiveCameraInternal()
            closeActiveControlBlock("device node changed on replug")
        }

        activeDevice = device
        val hasPerm = hasUsbPermission(device)
        if (!hasPerm && activeCtrlBlock != null) {
            closeActiveControlBlock("permission absent on refresh")
        }

        syncDeviceSnapshot(
            device = device,
            hasPerm = hasPerm,
            androidUvcCount = androidUvcDevices.size,
            libraryDevices = libraryDevices,
            monitorRegistered = monitorRegistered
        )
    }

    override fun requestUsbPermission(): Boolean {
        if (!isMonitoring) startMonitoring()
        ensureClientRegisteredAndFiltered()
        refreshDevices()
        val client = cameraClient ?: return false
        val device = activeDevice ?: findUvcUsbDevice() ?: run {
            Log.w(TAG, "requestUsbPermission failed: no UVC device attached")
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "No UVC webcam detected",
                lastError = "Connect the USB webcam over OTG before requesting UVC permission."
            )
            return false
        }
        activeDevice = device
        return try {
            Log.i(TAG, "Requesting UVC USB permission via MultiCameraClient for ${describeDeviceForLog(device)}")
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                statusMessage = "Requesting USB permission...",
                lastError = null
            )
            val ok = client.requestPermission(device)
            if (ok) {
                schedulePermissionTimeout(device)
            } else {
                val reg = isClientMonitorRegisteredForCurrentClient()
                Log.w(TAG, "MultiCameraClient.requestPermission returned false (appTrackedRegistered=$reg)")
                _uvcState.value = _uvcState.value.copy(
                    sessionState = UvcSessionState.ERROR,
                    statusMessage = "USB permission request failed",
                    lastError = "USBMonitor could not initiate permission request (appTrackedRegistered=$reg)."
                )
            }
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "Failed requesting UVC USB permission", t)
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "USB permission request failed",
                lastError = t.localizedMessage ?: t.javaClass.simpleName
            )
            false
        }
    }

    override fun startPreview(requestedResolution: UvcRequestedResolution) {
        if (!hasCameraPermission()) {
            Log.w(TAG, "startPreview blocked: Android CAMERA permission missing")
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "CAMERA permission required",
                lastError = "Grant Android CAMERA permission before opening UVC camera (required on Android 10+)."
            )
            return
        }
        if (!isMonitoring) {
            startMonitoring()
        } else {
            ensureClientRegisteredAndFiltered()
        }
        pendingResolution = requestedResolution

        val existingCam = activeCamera
        if (wantPreview && existingCam?.isCameraOpened() == true) {
            invalidatePendingSessionFrames(countAsDropped = false)
            resetFrameCounters()
            Log.i(TAG, "Updating UVC resolution to ${requestedResolution.width}x${requestedResolution.height}")
            _uvcState.value = _uvcState.value.copy(
                requestedResolution = requestedResolution,
                sessionState = UvcSessionState.CONNECTING,
                statusMessage = "Switching resolution to ${requestedResolution.width}x${requestedResolution.height}..."
            )
            existingCam.updateResolution(requestedResolution.width, requestedResolution.height)
            return
        }

        refreshDevices()
        val device = activeDevice ?: findUvcUsbDevice()
        if (device == null) {
            wantPreview = false
            Log.w(TAG, "startPreview aborted: no UVC webcam attached")
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                requestedResolution = requestedResolution,
                statusMessage = "No UVC webcam attached",
                lastError = "No USB Video Class (UVC) camera found in UsbManager."
            )
            return
        }

        activeDevice = device
        wantPreview = true
        invalidatePendingSessionFrames(countAsDropped = false)
        resetFrameCounters()

        val block = activeCtrlBlock
        val blockMatchesDevice = block != null && try {
            block.device?.deviceName == device.deviceName
        } catch (_: Throwable) {
            false
        }
        if (block != null && blockMatchesDevice && hasUsbPermission(device)) {
            openUvcPreviewWithCtrlBlock(device, block)
        } else {
            if (block != null && !blockMatchesDevice) {
                closeActiveControlBlock("control block mismatched active device")
            }
            Log.i(TAG, "Opening UVC preview requires USBMonitor control block; requesting permission/connect for ${describeDeviceForLog(device)}")
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                requestedResolution = requestedResolution,
                statusMessage = "Waiting for USB permission / UVC control block...",
                lastError = null
            )
            val requested = cameraClient?.requestPermission(device) ?: false
            if (!requested) {
                wantPreview = false
                Log.w(TAG, "startPreview failed: MultiCameraClient.requestPermission returned false")
                _uvcState.value = _uvcState.value.copy(
                    sessionState = UvcSessionState.ERROR,
                    statusMessage = "Failed to request USB permission",
                    lastError = "USBMonitor is not registered or could not request permission."
                )
            } else {
                schedulePermissionTimeout(device)
            }
        }
    }

    override fun stopPreview() {
        cancelPermissionTimeout()
        wantPreview = false
        invalidatePendingSessionFrames(countAsDropped = true)
        closeActiveCameraInternal()
        resetFrameCounters()
        Log.i(TAG, "Stopped UVC preview (sessionGen=${activeSessionGeneration.get()})")
        _uvcState.value = _uvcState.value.copy(
            sessionState = UvcSessionState.IDLE,
            negotiatedWidth = 0,
            negotiatedHeight = 0,
            negotiatedFormatLabel = "None",
            frameMetadata = UvcFrameMetadata(
                deliverySessionState = UvcFrameDeliveryState.STOPPED
            ),
            statusMessage = "UVC preview stopped",
            lastError = null
        )
    }

    override fun setFrameSink(sink: DirectUvcFrameSink?) {
        frameSink = sink
        if (sink == null) {
            invalidatePendingSessionFrames(countAsDropped = true)
            _uvcState.value = _uvcState.value.copy(
                frameMetadata = _uvcState.value.frameMetadata.copy(
                    deliverySessionState = if (wantPreview) {
                        UvcFrameDeliveryState.READY
                    } else {
                        UvcFrameDeliveryState.INACTIVE
                    },
                    rejectedOrDroppedFrameCount = rejectedOrDroppedCounter.get()
                )
            )
        } else if (wantPreview) {
            _uvcState.value = _uvcState.value.copy(
                frameMetadata = _uvcState.value.frameMetadata.copy(
                    deliverySessionState = UvcFrameDeliveryState.READY
                )
            )
        }
    }

    private fun openUvcPreviewWithCtrlBlock(
        device: UsbDevice,
        ctrlBlock: USBMonitor.UsbControlBlock
    ) {
        val texView = previewTextureView
        val surfaceReady = texView != null && (texView.isAvailable || isSurfaceReady) && texView.surfaceTexture != null
        if (texView == null || !surfaceReady) {
            Log.i(TAG, "Deferring UVC openCamera: TextureView surface not ready yet")
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.CONNECTING,
                requestedResolution = pendingResolution,
                statusMessage = "Waiting for UVC TextureView surface..."
            )
            return
        }

        closeActiveCameraInternal()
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

            val camera = CameraUVC(appContext, device).apply {
                setUsbControlBlock(ctrlBlock)
                setCameraStateCallBack(cameraStateCallback)
                addPreviewDataCallBack(previewDataCallback)
            }
            activeCamera = camera
            Log.i(
                TAG,
                "Opening CameraUVC (${pendingResolution.width}x${pendingResolution.height} MJPEG, " +
                    "device=${describeDeviceForLog(device)}, sessionGen=${activeSessionGeneration.get()})"
            )
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.CONNECTING,
                requestedResolution = pendingResolution,
                activeSessionGeneration = activeSessionGeneration.get(),
                statusMessage = "Opening UVC stream (${pendingResolution.width}x${pendingResolution.height} MJPEG)...",
                lastError = null
            )
            camera.openCamera(texView, request)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed opening UVC camera", t)
            wantPreview = false
            invalidatePendingSessionFrames(countAsDropped = true)
            closeActiveCameraInternal()
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                frameMetadata = _uvcState.value.frameMetadata.copy(
                    deliverySessionState = UvcFrameDeliveryState.ERROR,
                    lastFrameError = t.localizedMessage ?: t.javaClass.simpleName
                ),
                statusMessage = "Failed opening UVC stream",
                lastError = t.localizedMessage ?: t.javaClass.simpleName
            )
        }
    }

    private fun closeActiveCameraInternal() {
        val cam = activeCamera ?: return
        activeCamera = null
        try {
            cam.removePreviewDataCallBack(previewDataCallback)
            cam.setCameraStateCallBack(null)
            cam.closeCamera()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing UVC camera", t)
        }
    }

    private fun closeActiveControlBlock(reason: String) {
        val block = activeCtrlBlock ?: return
        activeCtrlBlock = null
        try {
            Log.i(TAG, "Closing UsbControlBlock ($reason)")
            block.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing UsbControlBlock ($reason)", t)
        }
    }

    private fun handleUsbDeviceDetached(device: UsbDevice?) {
        val detachedMatchesActive = device == null ||
            activeDevice == null ||
            activeDevice?.deviceName == device.deviceName
        if (detachedMatchesActive || wantPreview) {
            cancelPermissionTimeout()
            wantPreview = false
            invalidatePendingSessionFrames(countAsDropped = true)
            closeActiveCameraInternal()
            closeActiveControlBlock("USB detached")
            activeDevice = null
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.DISCONNECTED,
                hasUsbPermission = false,
                connectedDeviceName = null,
                connectedProductName = null,
                vendorIdHex = null,
                productIdHex = null,
                interfaceClassesSummary = "None",
                hasVideoInterface = false,
                hasAudioInterface = false,
                frameMetadata = _uvcState.value.frameMetadata.copy(
                    deliverySessionState = UvcFrameDeliveryState.STOPPED,
                    rejectedOrDroppedFrameCount = rejectedOrDroppedCounter.get(),
                    lastFrameError = "USB webcam detached"
                ),
                statusMessage = "USB webcam detached",
                lastError = "USB webcam detached (${describeDeviceForLog(device)})"
            )
        }
        refreshDevices()
    }

    private fun registerSystemUsbReceiver() {
        if (isSystemUsbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try {
            ContextCompat.registerReceiver(
                appContext,
                systemUsbReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isSystemUsbReceiverRegistered = true
            Log.i(TAG, "Registered UVC backend system USB attach/detach receiver (RECEIVER_EXPORTED)")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed registering UVC backend system USB receiver", t)
        }
    }

    private fun unregisterSystemUsbReceiver() {
        if (!isSystemUsbReceiverRegistered) return
        try {
            appContext.unregisterReceiver(systemUsbReceiver)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed unregistering UVC backend system USB receiver", t)
        } finally {
            isSystemUsbReceiverRegistered = false
        }
    }

    private fun isClientMonitorRegisteredForCurrentClient(): Boolean {
        val client = cameraClient ?: return false
        return registeredClientRef === client && isClientMonitorRegistered
    }

    private fun ensureClientRegisteredAndFiltered() {
        val client = cameraClient ?: return
        try {
            if (registeredClientRef !== client || !isClientMonitorRegistered) {
                Log.i(TAG, "Re-registering MultiCameraClient")
                client.register()
                registeredClientRef = client
                isClientMonitorRegistered = true
            }
            if (!hasAppliedGenericUvcFilter) {
                client.addDeviceFilters(listOf(genericUvcDeviceFilter))
                hasAppliedGenericUvcFilter = true
            }
            _uvcState.value = _uvcState.value.copy(
                isUvcMonitorRegistered = isClientMonitorRegisteredForCurrentClient()
            )
        } catch (t: Throwable) {
            registeredClientRef = null
            isClientMonitorRegistered = false
            _uvcState.value = _uvcState.value.copy(isUvcMonitorRegistered = false)
            Log.w(TAG, "Error verifying MultiCameraClient registration", t)
        }
    }

    private fun schedulePermissionTimeout(device: UsbDevice) {
        cancelPermissionTimeout()
        val targetName = device.deviceName
        val runnable = Runnable {
            if (_uvcState.value.sessionState == UvcSessionState.WAITING_USB_PERMISSION &&
                activeCtrlBlock == null
            ) {
                wantPreview = false
                val sysPerm = hasUsbPermission(activeDevice ?: device)
                val libCount = getLibraryUvcDevices().size
                val reason = "Timed out waiting for UVC permission/control block " +
                    "(usbPermission=$sysPerm, libraryDevices=$libCount, node=$targetName). Tap Retry to try again."
                Log.w(TAG, reason)
                _uvcState.value = _uvcState.value.copy(
                    sessionState = UvcSessionState.ERROR,
                    hasUsbPermission = sysPerm,
                    statusMessage = "USB permission / connect timed out",
                    lastError = reason
                )
            }
        }
        permissionTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, PERMISSION_TIMEOUT_MS)
    }

    private fun cancelPermissionTimeout() {
        permissionTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        permissionTimeoutRunnable = null
    }

    private fun getLibraryUvcDevices(): List<UsbDevice> {
        return try {
            cameraClient?.getDeviceList()?.filterNotNull().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "MultiCameraClient.getDeviceList failed", t)
            emptyList()
        }
    }

    private fun scanAndroidUvcDevices(): List<UsbDevice> {
        val map = try {
            usbManager?.deviceList
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        return map.values.filter { isUvcVideoDevice(it) }
    }

    private fun findUvcUsbDevice(): UsbDevice? {
        return getLibraryUvcDevices().firstOrNull() ?: scanAndroidUvcDevices().firstOrNull()
    }

    private fun isUvcVideoDevice(device: UsbDevice): Boolean {
        return try {
            if (device.deviceClass == UsbConstants.USB_CLASS_VIDEO) return true
            for (i in 0 until device.interfaceCount) {
                if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasUsbPermission(device: UsbDevice?): Boolean {
        device ?: return false
        return try {
            usbManager?.hasPermission(device) == true || cameraClient?.hasPermission(device) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun syncDeviceSnapshot(
        device: UsbDevice?,
        hasPerm: Boolean,
        androidUvcCount: Int = scanAndroidUvcDevices().size,
        libraryDevices: List<UsbDevice> = getLibraryUvcDevices(),
        monitorRegistered: Boolean = isClientMonitorRegisteredForCurrentClient()
    ) {
        if (device == null) return
        val product = try {
            device.productName
        } catch (_: SecurityException) {
            null
        }
        val devName = try {
            device.deviceName
        } catch (_: Throwable) {
            null
        }
        var hasVideo = device.deviceClass == UsbConstants.USB_CLASS_VIDEO
        var hasAudio = device.deviceClass == UsbConstants.USB_CLASS_AUDIO
        val ifaceLabels = mutableListOf<String>()
        try {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_VIDEO) hasVideo = true
                if (iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO) hasAudio = true
                ifaceLabels.add("#${iface.id}:${UsbDiagnosticsMonitor.usbClassLabel(iface.interfaceClass)}")
            }
        } catch (_: Throwable) {
            // Keep partial flags
        }
        val ifaceSummary = ifaceLabels.ifEmpty { listOf(UsbDiagnosticsMonitor.usbClassLabel(device.deviceClass)) }.joinToString(", ")

        val currentSessionState = _uvcState.value.sessionState
        val nextSessionState = if (currentSessionState == UvcSessionState.DISCONNECTED) {
            UvcSessionState.IDLE
        } else {
            currentSessionState
        }
        val nextLastError = if (currentSessionState == UvcSessionState.DISCONNECTED) null else _uvcState.value.lastError

        _uvcState.value = _uvcState.value.copy(
            sessionState = nextSessionState,
            isUvcMonitorRegistered = monitorRegistered,
            androidUvcDeviceCount = androidUvcCount,
            libraryDiscoveredDeviceCount = libraryDevices.size,
            libraryDiscoveredDeviceName = libraryDevices.firstOrNull()?.deviceName,
            connectedDeviceName = devName,
            connectedProductName = product,
            vendorIdHex = String.format("0x%04X", device.vendorId),
            productIdHex = String.format("0x%04X", device.productId),
            interfaceClassesSummary = ifaceSummary,
            hasVideoInterface = hasVideo,
            hasAudioInterface = hasAudio,
            hasUsbPermission = hasPerm,
            activeSessionGeneration = activeSessionGeneration.get(),
            lastError = nextLastError,
            statusMessage = when {
                nextSessionState == UvcSessionState.STREAMING -> _uvcState.value.statusMessage
                libraryDevices.isEmpty() && androidUvcCount > 0 ->
                    "Android sees UVC device, but UVC library did not discover it"
                hasPerm -> "UVC device ready (${product ?: devName ?: "USB webcam"})"
                else -> "UVC device detected (USB permission required)"
            }
        )
    }

    private fun describeDeviceForLog(device: UsbDevice?): String {
        if (device == null) return "none"
        val vid = String.format("0x%04X", device.vendorId)
        val pid = String.format("0x%04X", device.productId)
        val product = try {
            device.productName?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }
        return if (product != null) "$product ($vid:$pid)" else "$vid:$pid"
    }

    private fun resetFrameCounters() {
        receivedFrameCounter.set(0L)
        rawCallbackCounter.set(0L)
        validVisionFrameCounter.set(0L)
        rejectedOrDroppedCounter.set(0L)
        lastFrameErrorMessage = null
        fpsWindowStartMs = 0L
        fpsWindowFrameCount = 0L
        lastUiEmitMs = 0L
    }

    private fun invalidatePendingSessionFrames(countAsDropped: Boolean) {
        val nextGen = activeSessionGeneration.incrementAndGet()
        val pending = pendingFrameSlot.getAndSet(null)
        if (pending != null) {
            pending.frame.close()
            if (countAsDropped) {
                rejectedOrDroppedCounter.incrementAndGet()
            }
        }
        _uvcState.value = _uvcState.value.copy(activeSessionGeneration = nextGen)
    }

    private fun ensureDeliveryExecutor(): ExecutorService {
        synchronized(executorLock) {
            val existing = deliveryExecutor
            if (existing != null && !existing.isShutdown) {
                return existing
            }
            return Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "VisionEye-UvcFrameDelivery").apply {
                    priority = Thread.NORM_PRIORITY - 1
                }
            }.also { deliveryExecutor = it }
        }
    }

    private fun shutdownDeliveryExecutor() {
        synchronized(executorLock) {
            deliveryExecutor?.shutdownNow()
            deliveryExecutor = null
        }
    }

    private fun scheduleDeliveryDrain() {
        if (!drainScheduled.compareAndSet(false, true)) {
            return
        }
        try {
            ensureDeliveryExecutor().execute {
                try {
                    while (true) {
                        val pending = pendingFrameSlot.getAndSet(null) ?: break
                        val sink = frameSink
                        val isCurrentSession = wantPreview &&
                            pending.sessionGeneration == activeSessionGeneration.get()
                        if (!isCurrentSession || sink == null) {
                            pending.frame.close()
                            rejectedOrDroppedCounter.incrementAndGet()
                            continue
                        }
                        try {
                            sink.onFrame(pending.frame)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Error delivering UVC frame to sink", t)
                            lastFrameErrorMessage = t.localizedMessage ?: t.javaClass.simpleName
                            rejectedOrDroppedCounter.incrementAndGet()
                        } finally {
                            // Ensure frame is always released even if sink threw before closing.
                            pending.frame.close()
                        }
                    }
                } finally {
                    drainScheduled.set(false)
                    if (pendingFrameSlot.get() != null && wantPreview && frameSink != null) {
                        scheduleDeliveryDrain()
                    }
                }
            }
        } catch (t: Throwable) {
            drainScheduled.set(false)
            pendingFrameSlot.getAndSet(null)?.frame?.close()
            rejectedOrDroppedCounter.incrementAndGet()
            Log.w(TAG, "Failed scheduling UVC frame delivery", t)
        }
    }

    companion object {
        private const val TAG = "VisionEye_USB"
        private const val PERMISSION_TIMEOUT_MS = 4000L
    }
}
