package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import com.bibin.visioneye.camera.uvc.UvcDecodedPixelFormat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [CameraFrame] implementation wrapping an independent per-frame NV21 or RGBA [ByteArray] copy
 * emitted by [com.jiangdg.ausbc.camera.CameraUVC].
 *
 * Verified against libausbc 3.6.0 bytecode (`CameraUVC.frameCallBack$lambda$4`), which allocates
 * a fresh `ByteArray` per frame before invoking `IPreviewDataCallBack.onPreviewData`.
 * Pixel conversion to ARGB_8888 [Bitmap] executes lazily on the caller's background thread only
 * when [toBitmap] is called, and [release] clears the buffer reference immediately.
 */
class UvcCameraFrame(
    data: ByteArray,
    sessionId: Long,
    width: Int,
    height: Int,
    private val decodedFormat: UvcDecodedPixelFormat,
    arrivalElapsedMs: Long,
    rotationDegrees: Int = 0,
    isMirrored: Boolean = false,
    private val reusableBuffers: UvcReusableConversionBuffers? = null
) : CameraFrame {

    private var frameData: ByteArray? = data
    private val released = AtomicBoolean(false)
    private var borrowedReusableBuffers = false

    override val metadata: CameraFrameMetadata = CameraFrameMetadata(
        source = CameraFrameSource.DIRECT_UVC,
        sessionId = sessionId,
        width = width,
        height = height,
        pixelFormat = when (decodedFormat) {
            UvcDecodedPixelFormat.NV21 -> CameraFramePixelFormat.NV21
            UvcDecodedPixelFormat.RGBA -> CameraFramePixelFormat.RGBA
            UvcDecodedPixelFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported UVC pixel format")
        },
        rotationDegrees = rotationDegrees,
        isMirrored = isMirrored,
        arrivalElapsedMs = arrivalElapsedMs,
        sensorTimestampNs = null, // Hardware capture timestamp unavailable over USB UVC callback
        ownership = FrameBufferOwnership.OWNED_PER_FRAME_COPY
    )

    override val isReleased: Boolean
        get() = released.get()

    override fun toBitmap(): Bitmap {
        check(!released.get()) { "Cannot convert UvcCameraFrame after release()." }
        val bytes = frameData ?: error("UVC frame buffer already released.")
        val poolToUse = if (!borrowedReusableBuffers && reusableBuffers?.beginBorrow() == true) {
            borrowedReusableBuffers = true
            reusableBuffers
        } else if (borrowedReusableBuffers) {
            reusableBuffers
        } else {
            null
        }
        return UvcPixelConverter.toBitmap(
            data = bytes,
            width = metadata.width,
            height = metadata.height,
            format = decodedFormat,
            buffers = poolToUse
        )
    }

    override fun release() {
        if (released.compareAndSet(false, true)) {
            frameData = null
            if (borrowedReusableBuffers) {
                borrowedReusableBuffers = false
                reusableBuffers?.endBorrow()
            }
        }
    }
}
