package com.bibin.visioneye.camera.uvc

import android.content.Context
import android.view.View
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
 * Verified frame callback metrics and memory-ownership metadata from raw UVC preview delivery.
 * VisionEye does not wrap UVC byte buffers into fake CameraX ImageProxy objects.
 */
data class UvcFrameMetadata(
    val width: Int = 0,
    val height: Int = 0,
    val formatLabel: String = "None",
    val byteCount: Int = 0,
    val ownershipNote: String =
        "Per-frame NV21 ByteArray copy owned by the callback invocation; inspect synchronously or copy into a bounded buffer.",
    val receivedFrameCount: Long = 0L,
    val receivedFps: Double = 0.0,
    val lastFrameTimestampMs: Long = 0L
)

/**
 * Live diagnostic state for the isolated debug direct UVC backend.
 */
data class UvcDiagnosticState(
    val isSupportedInBuild: Boolean = false,
    val sessionState: UvcSessionState = UvcSessionState.IDLE,
    val connectedDeviceName: String? = null,
    val connectedProductName: String? = null,
    val vendorIdHex: String? = null,
    val productIdHex: String? = null,
    val hasUsbPermission: Boolean = false,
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

    fun formatDiagnosticReportSection(): String {
        val state = uvcState.value
        return buildString {
            appendLine("Direct UVC prototype (debug-only):")
            appendLine("  buildSupported=${state.isSupportedInBuild} sessionState=${state.sessionState.label}")
            appendLine(
                "  uvcDevice=${state.connectedProductName ?: state.connectedDeviceName ?: "None"} " +
                    "VID=${state.vendorIdHex ?: "N/A"} PID=${state.productIdHex ?: "N/A"} " +
                    "usbPermission=${state.hasUsbPermission}"
            )
            appendLine("  requestedResolution=${state.requestedResolution.width}x${state.requestedResolution.height}")
            appendLine("  negotiatedStream=${state.negotiatedResolutionLabel}")
            appendLine("  supportedPreviewSizes=${state.supportedPreviewSizes.take(8).ifEmpty { listOf("Unknown") }.joinToString(", ")}")
            appendLine(
                "  uvcFrame=${state.frameMetadata.width}x${state.frameMetadata.height} " +
                    "format=${state.frameMetadata.formatLabel} bytes=${state.frameMetadata.byteCount}"
            )
            appendLine(
                "  uvcReceivedFps=${String.format(Locale.US, "%.1f", state.frameMetadata.receivedFps)} " +
                    "uvcReceivedCount=${state.frameMetadata.receivedFrameCount}"
            )
            appendLine("  uvcBufferOwnership=${state.frameMetadata.ownershipNote}")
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
