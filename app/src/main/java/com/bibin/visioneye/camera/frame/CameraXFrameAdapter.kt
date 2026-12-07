package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy-until-needed adapter wrapping a CameraX [ImageProxy] as a [CameraFrame].
 *
 * Preserves existing [FrameAnalysisDispatcher] ownership guarantees:
 * - When [closeProxyOnRelease] is false, the dispatcher's `finally` block remains the sole owner
 *   closing [ImageProxy] after synchronous analysis returns.
 * - When [closeProxyOnRelease] is true, this adapter closes [ImageProxy] at most once on [release].
 * - Rejects [toBitmap] calls after [release] so callers cannot use stale buffers past closure.
 */
class CameraXFrameAdapter(
    private var imageProxy: ImageProxy?,
    source: CameraFrameSource = CameraFrameSource.PHONE_CAMERA_X,
    sessionId: Long = 0L,
    isMirrored: Boolean = false,
    arrivalElapsedMs: Long = SystemClock.elapsedRealtime(),
    private val closeProxyOnRelease: Boolean = false
) : CameraFrame {

    private val released = AtomicBoolean(false)

    override val metadata: CameraFrameMetadata = run {
        val proxy = requireNotNull(imageProxy) { "ImageProxy must not be null" }
        val sensorNs = proxy.imageInfo.timestamp.takeIf { it > 0L }
        CameraFrameMetadata(
            source = source,
            sessionId = sessionId,
            width = proxy.width,
            height = proxy.height,
            pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
            rotationDegrees = proxy.imageInfo.rotationDegrees,
            isMirrored = isMirrored,
            arrivalElapsedMs = arrivalElapsedMs,
            sensorTimestampNs = sensorNs,
            ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
        )
    }

    override val isReleased: Boolean
        get() = released.get()

    override fun toBitmap(): Bitmap {
        check(!released.get()) { "Cannot convert CameraXFrameAdapter after release()." }
        val proxy = imageProxy ?: error("ImageProxy already released.")
        return proxy.toBitmap()
    }

    override fun release() {
        if (released.compareAndSet(false, true)) {
            val proxy = imageProxy
            imageProxy = null
            if (closeProxyOnRelease) {
                proxy?.close()
            }
        }
    }
}
