package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Adapts a CameraX [ImageProxy] into a [VisionFrame] without eager Bitmap allocation or pixel copies.
 *
 * Ownership contract:
 * - When [closeImageProxyOnRelease] is true (default), [close] closes the underlying [ImageProxy]
 *   at most once via an atomic guard.
 * - When [closeImageProxyOnRelease] is false (e.g., when a dispatcher must still pass [imageProxy]
 *   to legacy [com.bibin.visioneye.camera.FrameAnalyzer]s before closing it), [close] marks this
 *   [VisionFrame] released without closing [imageProxy].
 */
class CameraXVisionFrame internal constructor(
    private val imageProxy: ImageProxy,
    override val source: VisionFrameSource,
    override val sourceId: String? = null,
    private val closeImageProxyOnRelease: Boolean = true
) : VisionFrame {

    override val width: Int = imageProxy.width
    override val height: Int = imageProxy.height
    override val format: VisionPixelFormat = resolvePixelFormat(imageProxy.format)
    override val rotationDegrees: Int = imageProxy.imageInfo.rotationDegrees
    override val timestampNs: Long =
        imageProxy.imageInfo.timestamp.takeIf { it > 0L } ?: SystemClock.elapsedRealtimeNanos()

    private val released = AtomicBoolean(false)
    override val isReleased: Boolean
        get() = released.get()

    override fun readData(): VisionFrameData {
        checkNotReleased()
        val planes = imageProxy.planes
        if (format == VisionPixelFormat.YUV_420_888 && planes.size >= 3) {
            return VisionFrameData.Yuv420_888(
                yPlane = FramePlane(
                    buffer = planes[0].buffer.asReadOnlyBuffer().apply { rewind() },
                    rowStride = planes[0].rowStride,
                    pixelStride = planes[0].pixelStride
                ),
                uPlane = FramePlane(
                    buffer = planes[1].buffer.asReadOnlyBuffer().apply { rewind() },
                    rowStride = planes[1].rowStride,
                    pixelStride = planes[1].pixelStride
                ),
                vPlane = FramePlane(
                    buffer = planes[2].buffer.asReadOnlyBuffer().apply { rewind() },
                    rowStride = planes[2].rowStride,
                    pixelStride = planes[2].pixelStride
                )
            )
        }
        if (format == VisionPixelFormat.RGBA_8888 && planes.isNotEmpty()) {
            val plane = planes[0]
            val buf = plane.buffer.asReadOnlyBuffer().apply { rewind() }
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            return VisionFrameData.Rgba8888(bytes = bytes, rowStride = plane.rowStride)
        }
        throw IllegalStateException(
            "Unsupported CameraX ImageProxy format=${imageProxy.format} planes=${planes.size}"
        )
    }

    override fun toBitmap(): Bitmap {
        checkNotReleased()
        return imageProxy.toBitmap()
    }

    override fun close() {
        if (released.compareAndSet(false, true) && closeImageProxyOnRelease) {
            imageProxy.close()
        }
    }

    private fun checkNotReleased() {
        check(!released.get()) { "VisionFrame has already been released." }
    }

    companion object {
        private fun resolvePixelFormat(imageFormat: Int): VisionPixelFormat = when (imageFormat) {
            ImageFormat.YUV_420_888 -> VisionPixelFormat.YUV_420_888
            ImageFormat.NV21 -> VisionPixelFormat.NV21
            PixelFormat.RGBA_8888 -> VisionPixelFormat.RGBA_8888
            else -> VisionPixelFormat.YUV_420_888
        }
    }
}

/**
 * Factory adapting CameraX [ImageProxy] frames into source-independent [VisionFrame] instances.
 */
object CameraXFrameAdapter {
    fun resolveSource(isExternalCamera: Boolean): VisionFrameSource {
        return if (isExternalCamera) {
            VisionFrameSource.CAMERAX_EXTERNAL_USB
        } else {
            VisionFrameSource.CAMERAX_BACK
        }
    }

    fun adapt(
        imageProxy: ImageProxy,
        source: VisionFrameSource = VisionFrameSource.CAMERAX_BACK,
        sourceId: String? = null,
        closeImageProxyOnRelease: Boolean = true
    ): VisionFrame {
        return CameraXVisionFrame(
            imageProxy = imageProxy,
            source = source,
            sourceId = sourceId,
            closeImageProxyOnRelease = closeImageProxyOnRelease
        )
    }
}
