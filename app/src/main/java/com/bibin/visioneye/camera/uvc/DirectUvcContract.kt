package com.bibin.visioneye.camera.uvc

import android.content.Context
import android.view.View
import com.bibin.visioneye.camera.frame.BoundedPipelineMetrics
import com.bibin.visioneye.camera.frame.CameraFrame
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Concrete UVC stream resolution (width x height in pixels).
 */
data class UvcResolution(
    val width: Int,
    val height: Int
) {
    val sizeKey: String
        get() = "${width}x${height}"

    val displayLabel: String
        get() = when {
            width == DEFAULT_CONSERVATIVE.width && height == DEFAULT_CONSERVATIVE.height ->
                "$width x $height (Conservative default)"
            width == 1280 && height == 720 -> "$width x $height (720p)"
            else -> "$width x $height"
        }

    companion object {
        val DEFAULT_CONSERVATIVE = UvcResolution(640, 480)
    }
}

/**
 * Lifecycle stage for the isolated debug direct UVC session.
 */
enum class UvcSessionState(val label: String) {
    IDLE("Idle"),
    DEVICE_DETECTED("Device detected"),
    PERMISSION_REQUIRED("Permission required"),
    WAITING_USB_PERMISSION("Waiting for permission"),
    CONNECTING("Connecting"),
    WAITING_FOR_FIRST_FRAME("Waiting for first frame"),
    STREAMING("Streaming"),
    DISCONNECTED("Disconnected"),
    ERROR("Error"),
    UNSUPPORTED_IN_BUILD("Unsupported in this build");

    val isLiveVideoActive: Boolean
        get() = this == STREAMING

    val isConnectingOrActive: Boolean
        get() = this == WAITING_USB_PERMISSION ||
            this == CONNECTING ||
            this == WAITING_FOR_FIRST_FRAME ||
            this == STREAMING
}

/**
 * Verified USB identity for the currently tracked UVC webcam.
 */
data class UvcUsbDeviceIdentity(
    val deviceName: String,
    val productName: String?,
    val vendorId: Int,
    val productId: Int,
    val hasVideoClassInterface: Boolean,
    val hasAudioClassInterface: Boolean = false
) {
    val vendorIdHex: String
        get() = String.format(Locale.US, "0x%04X", vendorId)

    val productIdHex: String
        get() = String.format(Locale.US, "0x%04X", productId)

    val identityKey: String
        get() = "$deviceName:$vendorIdHex:$productIdHex"

    val hardwareTypeKey: String
        get() = "$vendorIdHex:$productIdHex:${productName.orEmpty()}"

    val displayName: String
        get() = productName?.takeIf { it.isNotBlank() } ?: deviceName

    fun sameDeviceNodeAs(other: UvcUsbDeviceIdentity?): Boolean {
        if (other == null) return false
        return deviceName == other.deviceName &&
            vendorId == other.vendorId &&
            productId == other.productId
    }
}

/**
 * Decoded frame pixel format delivered by the direct UVC callback.
 */
enum class UvcDecodedPixelFormat(val label: String) {
    NV21("NV21 (YUV420SP)"),
    RGBA("RGBA"),
    UNKNOWN("Unknown")
}

/**
 * Verified frame callback metrics and memory-ownership metadata from raw UVC preview delivery.
 * VisionEye does not wrap UVC byte buffers into fake CameraX ImageProxy objects.
 */
data class UvcFrameMetadata(
    val width: Int = 0,
    val height: Int = 0,
    val decodedPixelFormat: String = "None",
    val byteCount: Int = 0,
    val ownershipNote: String =
        "Per-frame ByteArray copy owned by the callback invocation; inspected synchronously and cleared on stop or disconnect.",
    val validFrameCount: Long = 0L,
    val invalidFrameCount: Long = 0L,
    val receivedFps: Double = 0.0,
    val lastValidFrameElapsedMs: Long? = null,
    val timeSinceLastValidFrameMs: Long? = null,
    val lastInvalidFrameReason: String? = null
)

/**
 * Live diagnostic state for the isolated debug direct UVC backend.
 */
data class UvcDiagnosticState(
    val isSupportedInBuild: Boolean = false,
    val sessionState: UvcSessionState = UvcSessionState.IDLE,
    val sessionGeneration: Long = 0L,
    val activeDevice: UvcUsbDeviceIdentity? = null,
    val availableDevices: List<UvcUsbDeviceIdentity> = emptyList(),
    val hasUsbPermission: Boolean = false,
    val requestedResolution: UvcResolution = UvcResolution.DEFAULT_CONSERVATIVE,
    val negotiatedResolution: UvcResolution? = null,
    val supportedResolutions: List<UvcResolution> = emptyList(),
    val capabilitiesDiscoveredForHardwareKey: String? = null,
    val requestedTransportFormat: String = "MJPEG",
    val negotiatedTransportFormat: String = "Not negotiated",
    val frameMetadata: UvcFrameMetadata = UvcFrameMetadata(),
    val isStreamStalled: Boolean = false,
    val statusMessage: String = "Idle",
    val lastError: String? = null
) {
    val connectedDeviceName: String?
        get() = activeDevice?.deviceName

    val connectedProductName: String?
        get() = activeDevice?.productName

    val vendorIdHex: String?
        get() = activeDevice?.vendorIdHex

    val productIdHex: String?
        get() = activeDevice?.productIdHex

    val requestedResolutionLabel: String
        get() = "${requestedResolution.width} x ${requestedResolution.height}"

    val negotiatedResolutionLabel: String
        get() = negotiatedResolution?.let { "${it.width} x ${it.height}" } ?: "Not negotiated"

    val supportedPreviewSizes: List<String>
        get() = supportedResolutions.map { it.sizeKey }
}

/**
 * Debug-only direct UVC preview interface kept isolated from production CameraX pipelines.
 */
interface DirectUvcBridge {
    val uvcState: StateFlow<UvcDiagnosticState>

    fun createPreviewView(context: Context): View
    fun detachPreviewView(view: View) {}
    fun startMonitoring()
    fun stopMonitoring()
    fun refreshDevices()
    fun selectUvcDevice(deviceName: String) {}
    fun requestUsbPermission(): Boolean
    fun startPreview(requestedResolution: UvcResolution = UvcResolution.DEFAULT_CONSERVATIVE)
    fun selectResolution(resolution: UvcResolution)
    fun setRequestedResolution(resolution: UvcResolution) {}
    fun retryConnection()
    fun stopPreview()
    fun setFrameConsumer(consumer: ((CameraFrame) -> Unit)?)

    fun formatDiagnosticReportSection(
        inferenceMetrics: BoundedPipelineMetrics? = null
    ): String {
        val state = uvcState.value
        val frame = state.frameMetadata
        val supportedSizesText = if (state.supportedResolutions.isEmpty()) {
            "Not yet discovered"
        } else {
            state.supportedResolutions.joinToString(", ") { it.sizeKey }
        }
        return buildString {
            appendLine("Direct UVC prototype (debug-only):")
            appendLine("  buildSupported=${state.isSupportedInBuild} sessionState=${state.sessionState.label} gen=${state.sessionGeneration}")
            appendLine(
                "  uvcDevice=${state.connectedProductName ?: state.connectedDeviceName ?: "None"} " +
                    "node=${state.connectedDeviceName ?: "None"} " +
                    "VID=${state.vendorIdHex ?: "N/A"} PID=${state.productIdHex ?: "N/A"} " +
                    "usbPermission=${state.hasUsbPermission}"
            )
            appendLine("  requestedResolution=${state.requestedResolutionLabel} requestedFormat=${state.requestedTransportFormat}")
            appendLine("  negotiatedResolution=${state.negotiatedResolutionLabel} negotiatedTransportFormat=${state.negotiatedTransportFormat}")
            appendLine("  supportedPreviewSizes=$supportedSizesText")
            appendLine(
                "  uvcFrame=${frame.width}x${frame.height} " +
                    "decodedFormat=${frame.decodedPixelFormat} bytes=${frame.byteCount}"
            )
            appendLine(
                "  uvcValidFrames=${frame.validFrameCount} invalidFrames=${frame.invalidFrameCount} " +
                    "receivedFps=${String.format(Locale.US, "%.1f", frame.receivedFps)} " +
                    "timeSinceLastValidMs=${frame.timeSinceLastValidFrameMs ?: "N/A"}"
            )
            if (frame.lastInvalidFrameReason != null) {
                appendLine("  lastInvalidFrame=${frame.lastInvalidFrameReason}")
            }
            if (inferenceMetrics != null) {
                appendLine(
                    "  uvcYoloEnabled=${inferenceMetrics.isEnabled} " +
                        "admittedFps=${String.format(Locale.US, "%.1f", inferenceMetrics.admittedAnalysisFps)} " +
                        "completedFps=${String.format(Locale.US, "%.1f", inferenceMetrics.completedInferenceFps)}"
                )
                appendLine(
                    "  uvcYoloAnalyzed=${inferenceMetrics.completedInferenceCount} " +
                        "droppedOrSkipped=${inferenceMetrics.droppedOrSkippedCount} " +
                        "convertMs=${inferenceMetrics.lastConversionDurationMs} " +
                        "inferMs=${inferenceMetrics.lastInferenceDurationMs} " +
                        "totalMs=${inferenceMetrics.lastTotalProcessingDurationMs} " +
                        "frameAgeAtCompletionMs=${inferenceMetrics.lastProcessedFrameAgeMs ?: "N/A"}"
                )
                if (inferenceMetrics.lastError != null) {
                    appendLine("  uvcYoloError=${inferenceMetrics.lastError}")
                }
            }
            appendLine("  uvcBufferOwnership=${frame.ownershipNote}")
            appendLine("  uvcStatus=${state.statusMessage} stalled=${state.isStreamStalled} error=${state.lastError ?: "None"}")
        }
    }
}

/**
 * Instantiates the build-appropriate [DirectUvcBridge].
 */
object DirectUvcBridgeFactory {
    fun create(context: Context): DirectUvcBridge = createPlatformDirectUvcBridge(context)
}
