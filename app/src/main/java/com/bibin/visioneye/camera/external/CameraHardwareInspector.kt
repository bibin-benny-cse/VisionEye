package com.bibin.visioneye.camera.external

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalLensFacing
import androidx.camera.lifecycle.ProcessCameraProvider
import com.bibin.visioneye.camera.CameraState
import com.bibin.visioneye.camera.FrameAnalysisDiagnostics
import com.bibin.visioneye.camera.usb.UsbHostDiagnosticSnapshot

/**
 * Selectable camera source for diagnostic testing and reversible binding.
 */
enum class CameraSourceType(val displayName: String) {
    PHONE_BACK("Phone camera (Back)"),
    EXTERNAL_USB("USB webcam (External CameraX)"),
    DIRECT_UVC("USB webcam (Direct UVC)")
}

/**
 * Use-case combination profile for camera binding.
 * Allows isolating Preview + ImageAnalysis when external cameras cannot support 3 simultaneous streams.
 */
enum class CameraUseCaseProfile(val displayName: String) {
    FULL_THREE_USE_CASES("Preview + Analysis + Capture"),
    PREVIEW_AND_ANALYSIS("Preview + Analysis"),
    PREVIEW_ONLY("Preview only")
}

/**
 * Distinct hardware/pipeline verification states required before claiming USB webcam viability.
 */
enum class ExternalCameraFeasibilityState(val summary: String) {
    USB_DEVICE_NOT_DETECTED("USB device not detected"),
    USB_NON_VIDEO_DEVICE_DETECTED("USB device attached (no UVC video interface)"),
    USB_WEBCAM_CAMERA2_UNAVAILABLE("USB webcam detected, unavailable through Camera2"),
    CAMERA2_AVAILABLE_CAMERAX_UNAVAILABLE("Available through Camera2, unavailable through CameraX"),
    AVAILABLE_THROUGH_CAMERAX("Available through CameraX"),
    CAMERA_BINDING_FAILED("Camera binding failed"),
    PREVIEW_WORKING("Preview working (no analysis frames yet)"),
    ANALYSIS_FRAMES_RECEIVED("Analysis frames received")
}

/**
 * Camera2 characteristics summary for a single Camera2 device ID.
 */
data class Camera2DeviceDiagnostic(
    val cameraId: String,
    val lensFacing: Int?,
    val lensFacingLabel: String,
    val isExternal: Boolean,
    val hardwareLevelLabel: String,
    val yuvOutputSizes: List<String>,
    val previewOutputSizes: List<String>,
    val jpegOutputSizes: List<String>,
    val fpsRanges: List<String>,
    val supportsBackwardCompatible: Boolean
)

/**
 * CameraX [CameraInfo] summary for an enumerated CameraX camera.
 */
data class CameraXDeviceDiagnostic(
    val camera2Id: String?,
    val lensFacing: Int,
    val lensFacingLabel: String,
    val isExternal: Boolean,
    val implementationType: String,
    val supportedFpsRanges: List<String>,
    val sensorRotationDegrees: Int,
    val hasFlashUnit: Boolean
)

/**
 * Combined Camera2 + CameraX enumeration snapshot.
 */
data class CameraHardwareSnapshot(
    val camera2Devices: List<Camera2DeviceDiagnostic> = emptyList(),
    val cameraXDevices: List<CameraXDeviceDiagnostic> = emptyList(),
    val inspectionError: String? = null,
    val lastInspectedAtMs: Long = 0L
) {
    val externalCamera2Devices: List<Camera2DeviceDiagnostic>
        get() = camera2Devices.filter { it.isExternal }

    val externalCameraXDevices: List<CameraXDeviceDiagnostic>
        get() = cameraXDevices.filter { it.isExternal }

    val externalCamera2Ids: List<String>
        get() = externalCamera2Devices.map { it.cameraId }

    val externalCameraXIds: List<String>
        get() = externalCameraXDevices.mapNotNull { it.camera2Id }
}

/**
 * Enumerates Camera2 characteristics and CameraX [CameraInfo] entries without altering production
 * rear-camera defaults or opening any camera session.
 */
class CameraHardwareInspector(
    context: Context
) {
    private val appContext = context.applicationContext
    private val camera2Manager: CameraManager? =
        appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    /**
     * Inspects Camera2 and, if [provider] is supplied, CameraX available cameras.
     */
    fun inspect(provider: ProcessCameraProvider? = null): CameraHardwareSnapshot {
        val errors = mutableListOf<String>()

        val c2Devices = try {
            enumerateCamera2()
        } catch (t: Throwable) {
            Log.w(TAG, "Camera2 enumeration failed", t)
            errors.add("Camera2 inspection error: ${t.localizedMessage ?: t.javaClass.simpleName}")
            emptyList()
        }

        val cxDevices = if (provider != null) {
            try {
                enumerateCameraX(provider)
            } catch (t: Throwable) {
                Log.w(TAG, "CameraX enumeration failed", t)
                errors.add("CameraX inspection error: ${t.localizedMessage ?: t.javaClass.simpleName}")
                emptyList()
            }
        } else {
            emptyList()
        }

        return CameraHardwareSnapshot(
            camera2Devices = c2Devices,
            cameraXDevices = cxDevices,
            inspectionError = errors.takeIf { it.isNotEmpty() }?.joinToString("; "),
            lastInspectedAtMs = System.currentTimeMillis()
        )
    }

    private fun enumerateCamera2(): List<Camera2DeviceDiagnostic> {
        val manager = camera2Manager ?: return emptyList()
        val ids = manager.cameraIdList
        return ids.map { id ->
            val chars = manager.getCameraCharacteristics(id)
            val lens = chars.get(CameraCharacteristics.LENS_FACING)
            val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)

            val yuvSizes = formatSizes(streamMap?.getOutputSizes(ImageFormat.YUV_420_888))
            val previewSizes = formatSizes(streamMap?.getOutputSizes(SurfaceTexture::class.java))
            val jpegSizes = formatSizes(streamMap?.getOutputSizes(ImageFormat.JPEG))
            val fpsStrings = formatFpsRanges(fpsRanges)
            val backwardCompatible = capabilities?.any {
                it == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
            } == true

            Camera2DeviceDiagnostic(
                cameraId = id,
                lensFacing = lens,
                lensFacingLabel = camera2LensFacingLabel(lens),
                isExternal = lens == CameraMetadata.LENS_FACING_EXTERNAL,
                hardwareLevelLabel = hardwareLevelLabel(level),
                yuvOutputSizes = yuvSizes,
                previewOutputSizes = previewSizes,
                jpegOutputSizes = jpegSizes,
                fpsRanges = fpsStrings,
                supportsBackwardCompatible = backwardCompatible
            )
        }
    }

    private fun enumerateCameraX(provider: ProcessCameraProvider): List<CameraXDeviceDiagnostic> {
        return provider.availableCameraInfos.map { info ->
            val c2Id = extractCamera2Id(info)
            val facing = info.lensFacing
            val fpsRanges = try {
                info.supportedFrameRateRanges
                    .sortedWith(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
                    .map { "[${it.lower}, ${it.upper}]" }
            } catch (_: Throwable) {
                emptyList()
            }

            CameraXDeviceDiagnostic(
                camera2Id = c2Id,
                lensFacing = facing,
                lensFacingLabel = cameraXLensFacingLabel(facing),
                isExternal = isCameraXExternal(facing),
                implementationType = info.implementationType,
                supportedFpsRanges = fpsRanges,
                sensorRotationDegrees = info.sensorRotationDegrees,
                hasFlashUnit = info.hasFlashUnit()
            )
        }
    }

    companion object {
        private const val TAG = "CameraHardwareInspector"

        @OptIn(ExperimentalCamera2Interop::class)
        fun extractCamera2Id(cameraInfo: CameraInfo): String? {
            return try {
                Camera2CameraInfo.from(cameraInfo).cameraId
            } catch (_: Throwable) {
                null
            }
        }

        @OptIn(ExperimentalLensFacing::class)
        fun isCameraXExternal(lensFacing: Int): Boolean {
            return lensFacing == CameraSelector.LENS_FACING_EXTERNAL
        }

        @OptIn(ExperimentalLensFacing::class)
        fun cameraXLensFacingLabel(lensFacing: Int): String = when (lensFacing) {
            CameraSelector.LENS_FACING_BACK -> "Back"
            CameraSelector.LENS_FACING_FRONT -> "Front"
            CameraSelector.LENS_FACING_EXTERNAL -> "External"
            else -> "Unknown ($lensFacing)"
        }

        fun camera2LensFacingLabel(lensFacing: Int?): String = when (lensFacing) {
            CameraMetadata.LENS_FACING_BACK -> "Back"
            CameraMetadata.LENS_FACING_FRONT -> "Front"
            CameraMetadata.LENS_FACING_EXTERNAL -> "External"
            null -> "Unknown"
            else -> "Unknown ($lensFacing)"
        }

        fun hardwareLevelLabel(level: Int?): String = when (level) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            null -> "UNKNOWN"
            else -> "LEVEL($level)"
        }

        /**
         * Builds a strict [CameraSelector] targeting [targetCameraId] via [CameraFilter].
         * Returns no match (rather than silently falling back) if [targetCameraId] is absent.
         */
        fun buildSelectorForCameraId(targetCameraId: String): CameraSelector {
            val filter = CameraFilter { availableInfos ->
                availableInfos.filter { info ->
                    extractCamera2Id(info) == targetCameraId
                }
            }
            return CameraSelector.Builder()
                .addCameraFilter(filter)
                .build()
        }

        /**
         * Builds a selector matching any external CameraX camera when no specific ID was given.
         */
        @OptIn(ExperimentalLensFacing::class)
        fun buildExternalSelector(): CameraSelector {
            return CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_EXTERNAL)
                .build()
        }

        /**
         * Computes the objective external-camera feasibility stage from USB, Camera2, CameraX,
         * and live stream state without conflating USB enumeration with video frame streaming.
         */
        fun resolveExternalFeasibilityState(
            usbSnapshot: UsbHostDiagnosticSnapshot,
            hardwareSnapshot: CameraHardwareSnapshot,
            selectedSource: CameraSourceType,
            cameraState: CameraState,
            frameDiagnostics: FrameAnalysisDiagnostics,
            isExternalActiveSession: Boolean
        ): ExternalCameraFeasibilityState {
            if (selectedSource == CameraSourceType.EXTERNAL_USB && isExternalActiveSession) {
                when (cameraState) {
                    is CameraState.Error -> return ExternalCameraFeasibilityState.CAMERA_BINDING_FAILED
                    is CameraState.Streaming -> {
                        return if (frameDiagnostics.receivedFrameCount > 0L) {
                            ExternalCameraFeasibilityState.ANALYSIS_FRAMES_RECEIVED
                        } else {
                            ExternalCameraFeasibilityState.PREVIEW_WORKING
                        }
                    }
                    else -> Unit
                }
            } else if (selectedSource == CameraSourceType.EXTERNAL_USB && cameraState is CameraState.Error) {
                return ExternalCameraFeasibilityState.CAMERA_BINDING_FAILED
            }

            if (hardwareSnapshot.externalCameraXDevices.isNotEmpty()) {
                return ExternalCameraFeasibilityState.AVAILABLE_THROUGH_CAMERAX
            }
            if (hardwareSnapshot.externalCamera2Devices.isNotEmpty()) {
                return ExternalCameraFeasibilityState.CAMERA2_AVAILABLE_CAMERAX_UNAVAILABLE
            }
            if (usbSnapshot.hasVideoClassDevice) {
                return ExternalCameraFeasibilityState.USB_WEBCAM_CAMERA2_UNAVAILABLE
            }
            if (usbSnapshot.hasAnyUsbDevice) {
                return ExternalCameraFeasibilityState.USB_NON_VIDEO_DEVICE_DETECTED
            }
            return ExternalCameraFeasibilityState.USB_DEVICE_NOT_DETECTED
        }

        private fun formatSizes(sizes: Array<Size>?): List<String> {
            if (sizes == null || sizes.isEmpty()) return emptyList()
            return sizes
                .sortedByDescending { it.width * it.height }
                .take(8)
                .map { "${it.width}x${it.height}" }
        }

        private fun formatFpsRanges(ranges: Array<Range<Int>>?): List<String> {
            if (ranges == null || ranges.isEmpty()) return emptyList()
            return ranges
                .sortedWith(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
                .map { "[${it.lower}, ${it.upper}]" }
        }
    }
}
