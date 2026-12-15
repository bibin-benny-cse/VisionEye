package com.bibin.visioneye.camera.uvc

import android.content.Context
import android.view.View
import com.bibin.visioneye.camera.frame.VisionFrame
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Selectable preview resolution presets for the debug direct UVC feasibility test.
 * Defaults to 640x480 to maximize USB OTG bandwidth compatibility.
 */
enum class UvcRequestedResolution(
    val width: Int,
    val height: Int,
    val label: String
) {
    VGA_640X480(640, 480, "640 x 480 (MJPEG preferred)"),
    HD_1280X720(1280, 720, "1280 x 720 (720p)"),
    FHD_1920X1080(1920, 1080, "1920 x 1080 (1080p)")
}

/**
 * Distinguishes concrete USB/UVC discovery and streaming states without collapsing distinct
 * failures into a generic "Webcam not detected" message.
 */
enum class UvcDiscoveryCondition(val summary: String) {
    ANDROID_NO_USB_DEVICE("Android does not detect any USB device"),
    ANDROID_USB_NO_VIDEO_INTERFACE("Android detects USB device, but no UVC video interface is available"),
    ANDROID_UVC_LIBRARY_NOT_DISCOVERED("Android detects UVC device, but UVC library did not discover it"),
    CAMERA_PERMISSION_MISSING("Android CAMERA permission is missing (required for USB video on Android 10+)"),
    USB_PERMISSION_REQUIRED("UVC device detected, but USB permission is missing or denied"),
    CAMERA_OPEN_FAILED("UVC camera opening failed"),
    CAMERA_OPENED_NO_FRAMES("UVC camera opened, but no callback frames have arrived"),
    STREAMING_FRAMES("UVC camera opened and delivering frames"),
    READY_IDLE("UVC device discovered by library and ready; tap Start preview")
}

/**
 * Lifecycle stage for the isolated debug direct UVC preview session.
 */
enum class UvcSessionState(val label: String) {
    IDLE("Idle"),
    WAITING_USB_PERMISSION("Waiting for USB permission"),
    CONNECTING("Opening UVC stream"),
    STREAMING("Streaming"),
    DISCONNECTED("USB webcam disconnected"),
    ERROR("UVC error"),
    UNSUPPORTED_IN_BUILD("Unsupported in this build")
}

/**
 * Lifecycle stage for delivering validated UVC frames into the common [VisionFrame] pipeline.
 */
enum class UvcFrameDeliveryState(val label: String) {
    INACTIVE("Inactive"),
    READY("Waiting for UVC frames"),
    DELIVERING("Delivering VisionFrames"),
    STOPPED("Stopped"),
    ERROR("Frame validation/delivery error")
}

/**
 * Source-independent sink receiving accepted [VisionFrame] instances from a [DirectUvcBridge].
 *
 * Ownership transfer:
 * The caller transfers ownership of [frame] to [onFrame]; the sink MUST call [VisionFrame.close]
 * (typically via `FrameAnalysisDispatcher.dispatchFrame(frame)`).
 */
fun interface DirectUvcFrameSink {
    fun onFrame(frame: VisionFrame)
}

/**
 * Verified frame callback metrics and memory-ownership metadata from raw UVC preview delivery.
 * VisionEye does not wrap UVC byte buffers into fake CameraX ImageProxy objects.
 */
data class UvcFrameMetadata(
    val width: Int = 0,
    val height: Int = 0,
    val formatLabel: String = "None",
    val transportFormatLabel: String = "None",
    val byteCount: Int = 0,
    val ownershipNote: String =
        "Validated NV21 ByteArray copied per accepted frame, bounded to a 1-frame latest slot and released after dispatcher return.",
    val receivedFrameCount: Long = 0L,
    val rawCallbackCount: Long = 0L,
    val validVisionFrameCount: Long = 0L,
    val rejectedOrDroppedFrameCount: Long = 0L,
    val receivedFps: Double = 0.0,
    val lastFrameTimestampMs: Long = 0L,
    val lastFrameError: String? = null,
    val deliverySessionState: UvcFrameDeliveryState = UvcFrameDeliveryState.INACTIVE
)

/**
 * Live diagnostic state for the isolated debug direct UVC backend.
 */
data class UvcDiagnosticState(
    val isSupportedInBuild: Boolean = false,
    val sessionState: UvcSessionState = UvcSessionState.IDLE,
    val isUvcMonitorRegistered: Boolean = false,
    val androidUvcDeviceCount: Int = 0,
    val libraryDiscoveredDeviceCount: Int = 0,
    val libraryDiscoveredDeviceName: String? = null,
    val connectedDeviceName: String? = null,
    val connectedProductName: String? = null,
    val vendorIdHex: String? = null,
    val productIdHex: String? = null,
    val interfaceClassesSummary: String = "None",
    val hasVideoInterface: Boolean = false,
    val hasAudioInterface: Boolean = false,
    val hasUsbPermission: Boolean = false,
    val activeSessionGeneration: Long = 0L,
    val lastAttachDetachEvent: String? = null,
    val requestedResolution: UvcRequestedResolution = UvcRequestedResolution.VGA_640X480,
    val negotiatedWidth: Int = 0,
    val negotiatedHeight: Int = 0,
    val negotiatedFormatLabel: String = "None",
    val supportedPreviewSizes: List<String> = emptyList(),
    val frameMetadata: UvcFrameMetadata = UvcFrameMetadata(),
    val statusMessage: String = "Idle",
    val lastError: String? = null
) {
    val negotiatedResolutionLabel: String
        get() = if (negotiatedWidth > 0 && negotiatedHeight > 0) {
            "$negotiatedWidth x $negotiatedHeight ($negotiatedFormatLabel)"
        } else {
            "Not negotiated"
        }

    fun resolveDiscoveryCondition(usbSnapshot: UsbHostDiagnosticSnapshot): UvcDiscoveryCondition {
        return when {
            !usbSnapshot.hasCameraPermission -> UvcDiscoveryCondition.CAMERA_PERMISSION_MISSING
            sessionState == UvcSessionState.STREAMING && frameMetadata.rawCallbackCount > 0L ->
                UvcDiscoveryCondition.STREAMING_FRAMES
            sessionState == UvcSessionState.STREAMING ->
                UvcDiscoveryCondition.CAMERA_OPENED_NO_FRAMES
            sessionState == UvcSessionState.ERROR &&
                (lastError?.contains("permission", ignoreCase = true) == true || !hasUsbPermission) &&
                (androidUvcDeviceCount > 0 || usbSnapshot.hasVideoClassDevice) ->
                UvcDiscoveryCondition.USB_PERMISSION_REQUIRED
            sessionState == UvcSessionState.ERROR ->
                UvcDiscoveryCondition.CAMERA_OPEN_FAILED
            !usbSnapshot.hasAnyUsbDevice && androidUvcDeviceCount == 0 && libraryDiscoveredDeviceCount == 0 ->
                UvcDiscoveryCondition.ANDROID_NO_USB_DEVICE
            usbSnapshot.hasAnyUsbDevice && !usbSnapshot.hasVideoClassDevice && androidUvcDeviceCount == 0 ->
                UvcDiscoveryCondition.ANDROID_USB_NO_VIDEO_INTERFACE
            (usbSnapshot.hasVideoClassDevice || androidUvcDeviceCount > 0) && libraryDiscoveredDeviceCount == 0 ->
                UvcDiscoveryCondition.ANDROID_UVC_LIBRARY_NOT_DISCOVERED
            !hasUsbPermission ->
                UvcDiscoveryCondition.USB_PERMISSION_REQUIRED
            else ->
                UvcDiscoveryCondition.READY_IDLE
        }
    }
}

/**
 * Debug-only direct UVC preview interface kept isolated from production CameraX pipelines.
 */
interface DirectUvcBridge {
    val uvcState: StateFlow<UvcDiagnosticState>

    fun createPreviewView(context: Context): View
    fun startMonitoring()
    fun stopMonitoring()
    fun refreshDevices()
    fun requestUsbPermission(): Boolean
    fun startPreview(requestedResolution: UvcRequestedResolution)
    fun stopPreview()
    fun setFrameSink(sink: DirectUvcFrameSink?)

    fun formatDiagnosticReportSection(): String {
        val state = uvcState.value
        return buildString {
            appendLine("Direct UVC prototype (debug-only):")
            appendLine(
                "  buildSupported=${state.isSupportedInBuild} monitorRegistered=${state.isUvcMonitorRegistered} " +
                    "sessionState=${state.sessionState.label} sessionGen=${state.activeSessionGeneration}"
            )
            appendLine(
                "  androidUvcDevices=${state.androidUvcDeviceCount} " +
                    "libraryDiscovered=${state.libraryDiscoveredDeviceCount} " +
                    "libraryNode=${state.libraryDiscoveredDeviceName ?: "None"}"
            )
            appendLine(
                "  uvcDevice=${state.connectedProductName ?: state.connectedDeviceName ?: "None"} " +
                    "VID=${state.vendorIdHex ?: "N/A"} PID=${state.productIdHex ?: "N/A"} " +
                    "usbPermission=${state.hasUsbPermission}"
            )
            appendLine(
                "  interfaces=[${state.interfaceClassesSummary}] " +
                    "videoInterface=${state.hasVideoInterface} audioInterface=${state.hasAudioInterface}"
            )
            appendLine("  lastAttachDetachEvent=${state.lastAttachDetachEvent ?: "None"}")
            appendLine("  requestedResolution=${state.requestedResolution.width}x${state.requestedResolution.height}")
            appendLine("  negotiatedStream=${state.negotiatedResolutionLabel}")
            appendLine("  transportFormat=${state.frameMetadata.transportFormatLabel} decodedFormat=${state.frameMetadata.formatLabel}")
            appendLine("  supportedPreviewSizes=${state.supportedPreviewSizes.take(8).ifEmpty { listOf("Unknown") }.joinToString(", ")}")
            appendLine(
                "  uvcFrame=${state.frameMetadata.width}x${state.frameMetadata.height} " +
                    "bytes=${state.frameMetadata.byteCount} deliveryState=${state.frameMetadata.deliverySessionState.label}"
            )
            appendLine(
                "  uvcCallbacks=${state.frameMetadata.rawCallbackCount} " +
                    "validVisionFrames=${state.frameMetadata.validVisionFrameCount} " +
                    "rejectedOrDropped=${state.frameMetadata.rejectedOrDroppedFrameCount}"
            )
            appendLine(
                "  uvcReceivedFps=${String.format(Locale.US, "%.1f", state.frameMetadata.receivedFps)} " +
                    "uvcReceivedCount=${state.frameMetadata.receivedFrameCount}"
            )
            appendLine("  uvcBufferOwnership=${state.frameMetadata.ownershipNote}")
            appendLine("  uvcFrameError=${state.frameMetadata.lastFrameError ?: "None"}")
            appendLine("  uvcStatus=${state.statusMessage} error=${state.lastError ?: "None"}")
        }
    }
}

/**
 * Instantiates the build-appropriate [DirectUvcBridge].
 */
object DirectUvcBridgeFactory {
    fun create(context: Context): DirectUvcBridge = createPlatformDirectUvcBridge(context)
}
