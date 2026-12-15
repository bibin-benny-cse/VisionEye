package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Source-set-independent raw pixel format reported by a UVC preview callback.
 * Keeps debug-only `libausbc` types isolated to the `debug` source set.
 */
enum class UvcRawPixelFormat(val label: String) {
    NV21("NV21 (YUV420SP)"),
    RGBA("RGBA"),
    UNKNOWN("Unknown")
}

/**
 * Outcome of validating and adapting a raw UVC callback buffer into a [VisionFrame].
 */
sealed interface UvcFrameAdaptationResult {
    data class Accepted(val frame: VisionFrame) : UvcFrameAdaptationResult
    data class Rejected(val reason: String) : UvcFrameAdaptationResult
}

/**
 * Source-independent [VisionFrame] wrapping a tightly packed NV21 byte buffer owned exclusively
 * by this frame instance.
 *
 * Ownership contract:
 * - [ownedNv21Bytes] is owned solely by this [UvcVisionFrame] (copied at adaptation time when the
 *   underlying UVC library may reuse callback buffers).
 * - [close] idempotently marks the frame released and drops the buffer reference so post-release
 *   access throws [IllegalStateException] and memory can be reclaimed immediately.
 */
class UvcVisionFrame internal constructor(
    ownedNv21Bytes: ByteArray,
    override val width: Int,
    override val height: Int,
    override val sourceId: String? = null,
    override val rotationDegrees: Int = 0,
    override val timestampNs: Long = SystemClock.elapsedRealtimeNanos()
) : VisionFrame {

    override val source: VisionFrameSource = VisionFrameSource.DIRECT_UVC
    override val format: VisionPixelFormat = VisionPixelFormat.NV21

    private var nv21Bytes: ByteArray? = ownedNv21Bytes
    private val released = AtomicBoolean(false)

    override val isReleased: Boolean
        get() = released.get()

    override fun readData(): VisionFrameData {
        val bytes = synchronized(this) {
            checkNotReleased()
            nv21Bytes ?: error("VisionFrame buffer is unavailable after release.")
        }
        return VisionFrameData.Nv21(
            bytes = bytes,
            rowStride = width
        )
    }

    override fun toBitmap(): Bitmap {
        val bytes = synchronized(this) {
            checkNotReleased()
            nv21Bytes ?: error("VisionFrame buffer is unavailable after release.")
        }
        return nv21ToArgbBitmap(bytes, width, height)
    }

    override fun close() {
        if (released.compareAndSet(false, true)) {
            synchronized(this) {
                nv21Bytes = null
            }
        }
    }

    private fun checkNotReleased() {
        check(!released.get()) { "VisionFrame has already been released." }
    }

    companion object {
        /**
         * On-demand ITU-R BT.601 NV21 -> ARGB_8888 conversion avoiding JPEG encoding/decoding.
         * Never called unless a consumer explicitly requests [toBitmap].
         */
        internal fun nv21ToArgbBitmap(nv21: ByteArray, width: Int, height: Int): Bitmap {
            val frameSize = width * height
            val argb = IntArray(frameSize)
            for (j in 0 until height) {
                val uvp = frameSize + (j shr 1) * width
                var u = 0
                var v = 0
                var yp = j * width
                for (i in 0 until width) {
                    val y = (0xff and nv21[yp].toInt()) - 16
                    val yClamped = if (y < 0) 0 else y
                    if ((i and 1) == 0) {
                        val uvIndex = uvp + i
                        v = (0xff and nv21[uvIndex].toInt()) - 128
                        u = (0xff and nv21[uvIndex + 1].toInt()) - 128
                    }
                    val y1192 = 1192 * yClamped
                    var r = y1192 + 1634 * v
                    var g = y1192 - 833 * v - 400 * u
                    var b = y1192 + 2066 * u

                    r = r.coerceIn(0, 262143)
                    g = g.coerceIn(0, 262143)
                    b = b.coerceIn(0, 262143)

                    argb[yp] = (0xff000000.toInt()) or
                        ((r shl 6) and 0xff0000) or
                        ((g shr 2) and 0xff00) or
                        ((b shr 10) and 0xff)
                    yp++
                }
            }
            return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
        }
    }
}

/**
 * Validates raw UVC preview callback parameters and adapts valid tightly packed NV21 frames
 * into [VisionFrame] instances without fabricating CameraX `ImageProxy` objects.
 */
object UvcFrameAdapter {

    /**
     * Expected byte count for a tightly packed 4:2:0 NV21 frame with even dimensions.
     */
    fun expectedTightlyPackedNv21Size(width: Int, height: Int): Int {
        return (width * height * 3) / 2
    }

    /**
     * Validates [format], [width], [height], and [data] length before copying into an owned
     * [UvcVisionFrame]. Rejects unsupported formats and malformed sizes with zero buffer copy.
     */
    fun adapt(
        data: ByteArray?,
        width: Int,
        height: Int,
        format: UvcRawPixelFormat,
        deviceId: String? = null,
        rotationDegrees: Int = 0,
        timestampNs: Long = SystemClock.elapsedRealtimeNanos()
    ): UvcFrameAdaptationResult {
        if (format != UvcRawPixelFormat.NV21) {
            return UvcFrameAdaptationResult.Rejected(
                "Unsupported UVC callback format: ${format.label} (expected tightly packed NV21)"
            )
        }
        if (width <= 0 || height <= 0) {
            return UvcFrameAdaptationResult.Rejected(
                "Invalid UVC frame dimensions: ${width}x${height}"
            )
        }
        if (width % 2 != 0 || height % 2 != 0) {
            return UvcFrameAdaptationResult.Rejected(
                "Odd NV21 UVC frame dimensions unsupported: ${width}x${height}"
            )
        }
        if (data == null || data.isEmpty()) {
            return UvcFrameAdaptationResult.Rejected("UVC callback delivered null or empty frame buffer")
        }
        val expectedBytes = expectedTightlyPackedNv21Size(width, height)
        if (data.size != expectedBytes) {
            return UvcFrameAdaptationResult.Rejected(
                "Invalid NV21 buffer length=${data.size}B for ${width}x${height} (expected=${expectedBytes}B)"
            )
        }
        val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
        if (normalizedRotation !in setOf(0, 90, 180, 270)) {
            return UvcFrameAdaptationResult.Rejected("Unsupported rotationDegrees=$rotationDegrees")
        }

        // Copy only after full validation so we own the buffer independently of library reuse.
        val ownedCopy = data.copyOf()
        val frame = UvcVisionFrame(
            ownedNv21Bytes = ownedCopy,
            width = width,
            height = height,
            sourceId = deviceId,
            rotationDegrees = normalizedRotation,
            timestampNs = if (timestampNs > 0L) timestampNs else SystemClock.elapsedRealtimeNanos()
        )
        return UvcFrameAdaptationResult.Accepted(frame)
    }
}
