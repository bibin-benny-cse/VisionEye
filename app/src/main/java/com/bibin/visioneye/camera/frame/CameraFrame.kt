package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap

/**
 * Physical or backend origin of a camera frame entering VisionEye's shared inference pipeline.
 */
enum class CameraFrameSource(val displayName: String) {
    PHONE_CAMERA_X("Phone camera (CameraX)"),
    EXTERNAL_CAMERA_X("External USB (CameraX)"),
    DIRECT_UVC("USB webcam (Direct UVC)")
}

/**
 * Pixel encoding exposed by a [CameraFrame] prior to lazy Bitmap conversion.
 */
enum class CameraFramePixelFormat(val label: String) {
    CAMERAX_IMAGE_PROXY("CameraX ImageProxy"),
    NV21("NV21 (YUV420SP)"),
    RGBA("RGBA")
}

/**
 * Memory lifecycle contract for the backing image buffer of a [CameraFrame].
 */
enum class FrameBufferOwnership {
    /**
     * Buffer is owned by CameraX and closed synchronously when analysis finishes.
     */
    BORROWED_LIFECYCLE_MANAGED,

    /**
     * Backing ByteArray is an independent per-frame copy owned solely by this frame until [CameraFrame.release].
     */
    OWNED_PER_FRAME_COPY
}

/**
 * Source-independent metadata accompanying every [CameraFrame].
 *
 * Arrival time ([arrivalElapsedMs], monotonic SystemClock.elapsedRealtime) is kept distinct from
 * hardware [sensorTimestampNs] so host arrival timestamps are never mislabeled as sensor capture times.
 */
data class CameraFrameMetadata(
    val source: CameraFrameSource,
    val sessionId: Long,
    val width: Int,
    val height: Int,
    val pixelFormat: CameraFramePixelFormat,
    val rotationDegrees: Int = 0,
    val isMirrored: Boolean = false,
    val arrivalElapsedMs: Long,
    val sensorTimestampNs: Long? = null,
    val ownership: FrameBufferOwnership
)

/**
 * Common lightweight camera frame abstraction shared across CameraX and Direct UVC sources.
 *
 * Implementations defer Bitmap allocation/conversion until [toBitmap] is invoked so skipped or
 * overwritten frames pay zero pixel-conversion cost.
 */
interface CameraFrame : AutoCloseable {
    val metadata: CameraFrameMetadata
    val isReleased: Boolean

    fun toBitmap(): Bitmap

    fun release()

    override fun close() {
        release()
    }
}
