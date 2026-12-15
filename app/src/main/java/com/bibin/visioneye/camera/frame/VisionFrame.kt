package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import java.nio.ByteBuffer

/**
 * Identifies the physical or pipeline origin of a [VisionFrame].
 */
enum class VisionFrameSource(val displayName: String) {
    CAMERAX_BACK("Phone camera (CameraX Back)"),
    CAMERAX_EXTERNAL_USB("USB webcam (CameraX External)"),
    DIRECT_UVC("USB webcam (Direct UVC)")
}

/**
 * Pixel encoding of image data carried by a [VisionFrame].
 */
enum class VisionPixelFormat {
    YUV_420_888,
    NV21,
    RGBA_8888
}

/**
 * Read-only view of a single image plane, explicitly capturing [rowStride] and [pixelStride]
 * to handle device-specific CameraX padding without copying pixel buffers.
 */
data class FramePlane(
    val buffer: ByteBuffer,
    val rowStride: Int,
    val pixelStride: Int
)

/**
 * Source-independent payload views exposed by a [VisionFrame].
 */
sealed interface VisionFrameData {
    /**
     * Multi-planar YUV 4:2:0 frame (standard CameraX `ImageAnalysis` output).
     */
    data class Yuv420_888(
        val yPlane: FramePlane,
        val uPlane: FramePlane,
        val vPlane: FramePlane
    ) : VisionFrameData

    /**
     * Packed semi-planar YUV 4:2:0 NV21 buffer (Y plane followed by interleaved VU plane),
     * used by direct USB UVC preview callbacks.
     */
    data class Nv21(
        val bytes: ByteArray,
        val rowStride: Int
    ) : VisionFrameData

    /**
     * Packed 32-bit RGBA buffer.
     */
    data class Rgba8888(
        val bytes: ByteArray,
        val rowStride: Int
    ) : VisionFrameData
}

/**
 * Source-independent camera frame contract decoupling AI inference from CameraX [androidx.camera.core.ImageProxy]
 * and future direct UVC byte buffers.
 *
 * Ownership & lifecycle contract:
 * - A [VisionFrame] is valid only until [close] is invoked.
 * - Callers dispatching a [VisionFrame] own its lifecycle and must call [close] (e.g., via `use {}` or `finally`).
 * - Consumers must not retain references to [VisionFrame] or its underlying buffers after [analyze] returns.
 * - Accessing [readData] or [toBitmap] after [close] throws [IllegalStateException].
 */
interface VisionFrame : AutoCloseable {
    val source: VisionFrameSource
    val sourceId: String?
    val width: Int
    val height: Int
    val format: VisionPixelFormat
    val rotationDegrees: Int
    val timestampNs: Long
    val isReleased: Boolean

    /**
     * Returns zero-copy or direct buffer access to the frame's pixel data.
     *
     * @throws IllegalStateException if [isReleased] is true.
     */
    fun readData(): VisionFrameData

    /**
     * Converts this frame to an ARGB_8888 [Bitmap] on demand for consumers that require [Bitmap] input.
     * Not invoked unless explicitly requested by a consumer.
     *
     * @throws IllegalStateException if [isReleased] is true.
     */
    fun toBitmap(): Bitmap

    /**
     * Converts this frame to an ARGB_8888 [Bitmap] alongside ownership metadata indicating whether
     * a reusable destination buffer was populated in place.
     *
     * @throws IllegalStateException if [isReleased] is true.
     */
    fun toBitmapResult(): FrameBitmapResult = FrameBitmapResult(
        bitmap = toBitmap(),
        reusedDestination = false
    )

    /**
     * Idempotently releases this frame and any underlying camera buffer owned by this instance.
     */
    override fun close()
}

/**
 * Result of converting a [VisionFrame] into an ARGB_8888 [Bitmap].
 *
 * @property bitmap Decoded frame bitmap.
 * @property reusedDestination True only when an existing caller-owned destination [Bitmap]
 *           was safely reused in place; false when a fresh [Bitmap] was allocated.
 */
data class FrameBitmapResult(
    val bitmap: Bitmap,
    val reusedDestination: Boolean = false
)

/**
 * Source-independent analyzer consuming [VisionFrame] instances on a background analysis executor.
 */
fun interface VisionFrameAnalyzer {
    /**
     * Processes [frame] synchronously on the analysis thread.
     *
     * Implementations must NOT call [VisionFrame.close] or retain [frame] beyond this call;
     * the dispatcher owns frame release.
     */
    fun analyze(frame: VisionFrame)
}
