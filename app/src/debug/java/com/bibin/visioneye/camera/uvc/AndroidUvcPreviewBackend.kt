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

    @Volatile
    private var isMonitoring = false

    @Volatile
    private var isSurfaceReady = false

    @Volatile
    private var wantPreview = false

    @Volatile
    private var pendingResolution = UvcRequestedResolution.VGA_640X480

    private val receivedFrameCounter = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)
    private val metricsLock = Any()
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
            val callbackGen = sessionGeneration.get()
            if (!wantPreview) return
            val totalCount = receivedFrameCounter.incrementAndGet()
            val nowMs = SystemClock.elapsedRealtime()
            val nowWallMs = System.currentTimeMillis()
            val byteSize = data?.size ?: 0
            val formatText = when (format) {
                IPreviewDataCallBack.DataFormat.NV21 -> "NV21 (YUV420SP)"
                IPreviewDataCallBack.DataFormat.RGBA -> "RGBA"
            }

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

                shouldEmit = totalCount == 1L || (nowMs - lastUiEmitMs) >= 250L
                if (shouldEmit) {
                    lastUiEmitMs = nowMs
                }
            }

            if (shouldEmit) {
                val cameraReq = activeCamera?.getCameraRequest()
                val actualW = cameraReq?.previewWidth?.takeIf { it > 0 } ?: width
                val actualH = cameraReq?.previewHeight?.takeIf { it > 0 } ?: height
                val negotiatedFormat = when (cameraReq?.previewFormat) {
                    CameraRequest.PreviewFormat.FORMAT_YUYV -> "YUYV -> $formatText"
                    CameraRequest.PreviewFormat.FORMAT_MJPEG -> "MJPEG -> $formatText"
                    null -> formatText
                }
                _uvcState.update { current ->
                    if (!wantPreview || sessionGeneration.get() != callbackGen) {
                        return@update current
                    }
                    current.copy(
                        sessionState = UvcSessionState.STREAMING,
                        negotiatedWidth = actualW,
                        negotiatedHeight = actualH,
                        negotiatedFormatLabel = negotiatedFormat,
                        frameMetadata = UvcFrameMetadata(
                            width = width,
                            height = height,
                            formatLabel = formatText,
                            byteCount = byteSize,
                            ownershipNote =
                                "Per-frame ByteArray copy (${byteSize}B NV21/YUV420SP) allocated by CameraUVC; valid after return, do not retain unbounded history.",
                            receivedFrameCount = totalCount,
                            receivedFps = currentFps,
                            lastFrameTimestampMs = nowWallMs
                        ),
                        statusMessage = "Streaming UVC frames",
                        lastError = null
                    )
                }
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
                        _uvcState.update { current ->
                            if (!wantPreview) return@update current
                            current.copy(
                                sessionState = UvcSessionState.STREAMING,
                                negotiatedWidth = req?.previewWidth ?: pendingResolution.width,
                                negotiatedHeight = req?.previewHeight ?: pendingResolution.height,
                                negotiatedFormatLabel = formatStr,
                                supportedPreviewSizes = sizes,
                                statusMessage = "UVC camera opened (${req?.previewWidth ?: 0}x${req?.previewHeight ?: 0} $formatStr)",
                                lastError = null
                            )
                        }
                    }
                    ICameraStateCallBack.State.CLOSED -> {
                        _uvcState.update { current ->
                            if (current.sessionState != UvcSessionState.DISCONNECTED &&
                                current.sessionState != UvcSessionState.ERROR
                            ) {
                                current.copy(
                                    sessionState = UvcSessionState.IDLE,
                                    statusMessage = "UVC camera closed"
                                )
                            } else {
                                current
                            }
                        }
                    }
                    ICameraStateCallBack.State.ERROR -> {
                        val err = msg ?: "Unknown UVC error"
                        Log.w(TAG, "UVC camera error: $err")
                        wantPreview = false
                        sessionGeneration.incrementAndGet()
                        _uvcState.update { current ->
                            current.copy(
                                sessionState = UvcSessionState.ERROR,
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
            Log.d(TAG, "onAttachDev: ${device?.deviceName}")
            refreshDevices()
        }

        override fun onDetachDec(device: UsbDevice?) {
            val devName = try {
                device?.deviceName
            } catch (_: Throwable) {
                null
            }
            val detachedLabel = try {
                device?.productName ?: devName
            } catch (_: Throwable) {
                devName
            } ?: "unknown"
            Log.w(TAG, "onDetachDec: $devName")
            val wasActive = activeDevice?.deviceName == devName
            if (wasActive || wantPreview) {
                wantPreview = false
                closeActiveCameraInternal()
                activeCtrlBlock = null
                activeDevice = null
                _uvcState.update { current ->
                    current.copy(
                        sessionState = UvcSessionState.DISCONNECTED,
                        hasUsbPermission = false,
                        connectedDeviceName = null,
                        connectedProductName = null,
                        vendorIdHex = null,
                        productIdHex = null,
                        statusMessage = "USB webcam detached",
                        lastError = "USB webcam detached ($detachedLabel)"
                    )
                }
            }
            refreshDevices()
        }

        override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            Log.d(TAG, "onConnectDev: ${device?.deviceName}, hasCtrlBlock=${ctrlBlock != null}")
            if (device == null || ctrlBlock == null) return
            activeDevice = device
            activeCtrlBlock = ctrlBlock
            syncDeviceSnapshot(device, hasPerm = true)
            if (wantPreview) {
                openUvcPreviewWithCtrlBlock(device, ctrlBlock)
            }
        }

        override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            Log.d(TAG, "onDisConnectDec: ${device?.deviceName}")
            closeActiveCameraInternal()
            activeCtrlBlock = null
        }

        override fun onCancelDev(device: UsbDevice?) {
            Log.w(TAG, "onCancelDev: permission denied or cancelled for ${device?.deviceName}")
            wantPreview = false
            syncDeviceSnapshot(device, hasPerm = false)
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                hasUsbPermission = false,
                statusMessage = "USB permission denied",
                lastError = "USB host permission was denied or cancelled by the user."
            )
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
            refreshDevices()
            return
        }
        try {
            val client = MultiCameraClient(appContext, deviceConnectCallback)
            client.openDebug(false)
            client.register()
            cameraClient = client
            isMonitoring = true
            refreshDevices()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting MultiCameraClient", t)
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "UVC initialization failed",
                lastError = t.localizedMessage ?: t.javaClass.simpleName
            )
        }
    }

    override fun stopMonitoring() {
        wantPreview = false
        closeActiveCameraInternal()
        try {
            activeCtrlBlock?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing UsbControlBlock", t)
        } finally {
            activeCtrlBlock = null
        }
        activeDevice = null
        previewTextureView?.surfaceTextureListener = null
        previewTextureView = null
        isSurfaceReady = false
        try {
            // Unregister receiver & close USB FD without calling USBMonitor.destroy(),
            // because USBMonitor is a process singleton whose destroy() permanently disables reuse.
            cameraClient?.unRegister()
        } catch (t: Throwable) {
            Log.w(TAG, "Error unregistering MultiCameraClient", t)
        } finally {
            cameraClient = null
            isMonitoring = false
        }
        _uvcState.value = UvcDiagnosticState(
            isSupportedInBuild = true,
            sessionState = UvcSessionState.IDLE,
            statusMessage = "UVC monitor stopped"
        )
    }

    override fun refreshDevices() {
        val device = findUvcUsbDevice()
        if (device == null) {
            activeDevice = null
            if (!wantPreview) {
                _uvcState.value = _uvcState.value.copy(
                    connectedDeviceName = null,
                    connectedProductName = null,
                    vendorIdHex = null,
                    productIdHex = null,
                    hasUsbPermission = false,
                    statusMessage = if (hasCameraPermission()) {
                        "No UVC video device attached"
                    } else {
                        "CAMERA permission not granted"
                    }
                )
            }
            return
        }

        activeDevice = device
        val hasPerm = hasUsbPermission(device)
        syncDeviceSnapshot(device, hasPerm)
    }

    override fun requestUsbPermission(): Boolean {
        if (!isMonitoring) startMonitoring()
        val client = cameraClient ?: return false
        val device = findUvcUsbDevice() ?: run {
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "No UVC webcam detected",
                lastError = "Connect the USB webcam over OTG before requesting UVC permission."
            )
            return false
        }
        activeDevice = device
        return try {
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                statusMessage = "Requesting USB permission...",
                lastError = null
            )
            client.requestPermission(device)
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
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "CAMERA permission required",
                lastError = "Grant Android CAMERA permission before opening UVC camera (required on Android 10+)."
            )
            return
        }
        if (!isMonitoring) {
            startMonitoring()
        }
        pendingResolution = requestedResolution

        val existingCam = activeCamera
        if (wantPreview && existingCam?.isCameraOpened() == true) {
            resetFrameCounters()
            _uvcState.value = _uvcState.value.copy(
                requestedResolution = requestedResolution,
                sessionState = UvcSessionState.CONNECTING,
                statusMessage = "Switching resolution to ${requestedResolution.width}x${requestedResolution.height}..."
            )
            existingCam.updateResolution(requestedResolution.width, requestedResolution.height)
            return
        }

        val device = findUvcUsbDevice()
        if (device == null) {
            wantPreview = false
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
        resetFrameCounters()

        val block = activeCtrlBlock
        if (block != null && hasUsbPermission(device)) {
            openUvcPreviewWithCtrlBlock(device, block)
        } else {
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.WAITING_USB_PERMISSION,
                requestedResolution = requestedResolution,
                statusMessage = "Waiting for USB permission...",
                lastError = null
            )
            val requested = cameraClient?.requestPermission(device) ?: false
            if (!requested) {
                wantPreview = false
                _uvcState.value = _uvcState.value.copy(
                    sessionState = UvcSessionState.ERROR,
                    statusMessage = "Failed to request USB permission",
                    lastError = "USBMonitor is not registered."
                )
            }
        }
    }

    override fun stopPreview() {
        wantPreview = false
        sessionGeneration.incrementAndGet()
        closeActiveCameraInternal()
        resetFrameCounters()
        _uvcState.update { current ->
            current.copy(
                sessionState = UvcSessionState.IDLE,
                negotiatedWidth = 0,
                negotiatedHeight = 0,
                negotiatedFormatLabel = "None",
                frameMetadata = UvcFrameMetadata(),
                statusMessage = "UVC preview stopped",
                lastError = null
            )
        }
    }

    private fun openUvcPreviewWithCtrlBlock(
        device: UsbDevice,
        ctrlBlock: USBMonitor.UsbControlBlock
    ) {
        val texView = previewTextureView
        if (texView == null || !texView.isAvailable || !isSurfaceReady) {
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
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.CONNECTING,
                requestedResolution = pendingResolution,
                statusMessage = "Opening UVC stream (${pendingResolution.width}x${pendingResolution.height} MJPEG)...",
                lastError = null
            )
            camera.openCamera(texView, request)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed opening UVC camera", t)
            closeActiveCameraInternal()
            wantPreview = false
            _uvcState.value = _uvcState.value.copy(
                sessionState = UvcSessionState.ERROR,
                statusMessage = "Failed opening UVC stream",
                lastError = t.localizedMessage ?: t.javaClass.simpleName
            )
        }
    }

    private fun closeActiveCameraInternal() {
        sessionGeneration.incrementAndGet()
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

    private fun findUvcUsbDevice(): UsbDevice? {
        try {
            val fromClient = cameraClient?.getDeviceList()?.firstOrNull()
            if (fromClient != null) return fromClient
        } catch (_: Throwable) {
            // Fall back to UsbManager scan below
        }
        val map = try {
            usbManager?.deviceList
        } catch (_: Throwable) {
            null
        } ?: return null

        return map.values.firstOrNull { dev ->
            isUvcVideoDevice(dev)
        }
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

    private fun syncDeviceSnapshot(device: UsbDevice?, hasPerm: Boolean) {
        if (device == null) return
        val product = try {
            device.productName
        } catch (_: Throwable) {
            null
        }
        val devName = try {
            device.deviceName
        } catch (_: Throwable) {
            null
        }
        val vidHex = try {
            String.format("0x%04X", device.vendorId)
        } catch (_: Throwable) {
            null
        }
        val pidHex = try {
            String.format("0x%04X", device.productId)
        } catch (_: Throwable) {
            null
        }
        _uvcState.update { current ->
            val preserveStatus = current.sessionState == UvcSessionState.STREAMING ||
                current.sessionState == UvcSessionState.CONNECTING
            current.copy(
                connectedDeviceName = devName,
                connectedProductName = product,
                vendorIdHex = vidHex,
                productIdHex = pidHex,
                hasUsbPermission = hasPerm,
                statusMessage = when {
                    preserveStatus -> current.statusMessage
                    hasPerm -> "UVC device ready (${product ?: devName ?: "USB webcam"})"
                    else -> "UVC device detected (USB permission required)"
                }
            )
        }
    }

    private fun resetFrameCounters() {
        receivedFrameCounter.set(0L)
        synchronized(metricsLock) {
            fpsWindowStartMs = 0L
            fpsWindowFrameCount = 0L
            lastUiEmitMs = 0L
        }
    }

    companion object {
        private const val TAG = "AndroidUvcBackend"
    }
}
