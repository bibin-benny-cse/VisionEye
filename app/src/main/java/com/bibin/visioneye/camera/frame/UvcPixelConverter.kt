package com.bibin.visioneye.camera.frame

import android.graphics.Bitmap
import com.bibin.visioneye.camera.uvc.UvcDecodedPixelFormat

/**
 * Reusable pixel/bitmap scratchpad owned by the background conversion/inference path.
 *
 * Uses synchronized borrow/retire tracking so [requestRelease] never recycles a [Bitmap]
 * while a background worker still holds a frame created from this pool.
 */
class UvcReusableConversionBuffers {
    private val bufferLock = Any()
    private var argbPixels: IntArray? = null
    private var reusableBitmap: Bitmap? = null
    private var activeBorrowCount: Int = 0
    private var retireRequested: Boolean = false

    fun beginBorrow(): Boolean = synchronized(bufferLock) {
        if (retireRequested) return false
        activeBorrowCount += 1
        return true
    }

    fun endBorrow() {
        val bitmapToRecycle: Bitmap?
        synchronized(bufferLock) {
            if (activeBorrowCount > 0) {
                activeBorrowCount -= 1
            }
            bitmapToRecycle = if (retireRequested && activeBorrowCount == 0) {
                releaseStorageLocked()
            } else {
                null
            }
        }
        recycleBitmapSafely(bitmapToRecycle)
    }

    fun acquireArgbBuffer(pixelCount: Int): IntArray = synchronized(bufferLock) {
        val current = argbPixels
        if (current != null && current.size >= pixelCount) {
            return current
        }
        return IntArray(pixelCount).also { argbPixels = it }
    }

    fun acquireBitmap(width: Int, height: Int): Bitmap {
        val oldBitmapToRecycle: Bitmap?
        val result: Bitmap
        synchronized(bufferLock) {
            val current = reusableBitmap
            if (current != null && !current.isRecycled && current.width == width && current.height == height) {
                return current
            }
            oldBitmapToRecycle = current
            result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            reusableBitmap = result
        }
        recycleBitmapSafely(oldBitmapToRecycle)
        return result
    }

    /**
     * Marks pooled buffers for release. If a worker currently borrows the bitmap, actual
     * recycling is deferred until [endBorrow] brings the borrow count to zero.
     */
    fun release() {
        val bitmapToRecycle: Bitmap?
        synchronized(bufferLock) {
            retireRequested = true
            bitmapToRecycle = if (activeBorrowCount == 0) {
                releaseStorageLocked()
            } else {
                null
            }
        }
        recycleBitmapSafely(bitmapToRecycle)
    }

    fun resetForNewSession() {
        synchronized(bufferLock) {
            retireRequested = false
        }
    }

    private fun releaseStorageLocked(): Bitmap? {
        argbPixels = null
        val bmp = reusableBitmap
        reusableBitmap = null
        return bmp
    }

    private fun recycleBitmapSafely(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

/**
 * Validation result for raw decoded UVC buffers prior to pixel conversion.
 */
data class UvcPixelValidation(
    val isValid: Boolean,
    val expectedExactByteCount: Long,
    val failureReason: String? = null
) {
    val expectedMinByteCount: Long
        get() = expectedExactByteCount
}

/**
 * Pure pixel-format validator and BT.601 NV21 / RGBA to ARGB_8888 converter without intermediate
 * JPEG compression/decompression.
 *
 * Enforces exact tightly packed buffer lengths (no unmodeled row-stride padding guessing).
 */
object UvcPixelConverter {

    fun validateLayout(
        isNullBuffer: Boolean,
        byteCount: Int,
        width: Int,
        height: Int,
        format: UvcDecodedPixelFormat
    ): UvcPixelValidation {
        if (isNullBuffer) {
            return UvcPixelValidation(false, 0L, "Null frame buffer")
        }
        if (width <= 0 || height <= 0) {
            return UvcPixelValidation(false, 0L, "Invalid dimensions (${width}x${height})")
        }
        if (format == UvcDecodedPixelFormat.UNKNOWN) {
            return UvcPixelValidation(false, 0L, "Unsupported decoded pixel format")
        }
        if (format == UvcDecodedPixelFormat.NV21 && (width % 2 != 0 || height % 2 != 0)) {
            return UvcPixelValidation(
                isValid = false,
                expectedExactByteCount = 0L,
                failureReason = "NV21 requires even width/height (got ${width}x${height})"
            )
        }
        val pixelCount = width.toLong() * height.toLong()
        val expected = when (format) {
            UvcDecodedPixelFormat.NV21 -> (pixelCount * 3L) / 2L
            UvcDecodedPixelFormat.RGBA -> pixelCount * 4L
            UvcDecodedPixelFormat.UNKNOWN -> 0L
        }
        if (byteCount <= 0 || byteCount.toLong() != expected) {
            val relation = if (byteCount.toLong() < expected) "Truncated" else "Oversized/ambiguous"
            return UvcPixelValidation(
                isValid = false,
                expectedExactByteCount = expected,
                failureReason = "$relation ${format.label} buffer (${byteCount}B != expected ${expected}B)"
            )
        }
        return UvcPixelValidation(isValid = true, expectedExactByteCount = expected)
    }

    /**
     * Converts packed NV21 (Y plane followed by interleaved V, U pairs per 2x2 chroma block)
     * into packed ARGB_8888 integers using full-range BT.601 fixed-point coefficients.
     */
    fun nv21ToArgbPixels(
        nv21: ByteArray,
        width: Int,
        height: Int,
        reusableArgb: IntArray? = null
    ): IntArray {
        val validation = validateLayout(false, nv21.size, width, height, UvcDecodedPixelFormat.NV21)
        require(validation.isValid) { validation.failureReason ?: "Invalid NV21 layout" }

        val frameSize = width * height
        val out = if (reusableArgb != null && reusableArgb.size >= frameSize) {
            reusableArgb
        } else {
            IntArray(frameSize)
        }

        var yIndex = 0
        for (row in 0 until height) {
            val uvRowStart = frameSize + (row shr 1) * width
            for (col in 0 until width) {
                val y = nv21[yIndex].toInt() and 0xFF
                val uvOffset = uvRowStart + (col and -2)
                // NV21 stores V (Cr) first, U (Cb) second
                val v = (nv21[uvOffset].toInt() and 0xFF) - 128
                val u = (nv21[uvOffset + 1].toInt() and 0xFF) - 128

                val yFixed = y shl 10
                val r = ((yFixed + 1436 * v + 512) shr 10).coerceIn(0, 255)
                val g = ((yFixed - 352 * u - 731 * v + 512) shr 10).coerceIn(0, 255)
                val b = ((yFixed + 1815 * u + 512) shr 10).coerceIn(0, 255)

                out[yIndex] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                yIndex++
            }
        }
        return out
    }

    /**
     * Converts packed RGBA byte tuples [R, G, B, A] into packed ARGB_8888 integers.
     */
    fun rgbaToArgbPixels(
        rgba: ByteArray,
        width: Int,
        height: Int,
        reusableArgb: IntArray? = null
    ): IntArray {
        val validation = validateLayout(false, rgba.size, width, height, UvcDecodedPixelFormat.RGBA)
        require(validation.isValid) { validation.failureReason ?: "Invalid RGBA layout" }

        val frameSize = width * height
        val out = if (reusableArgb != null && reusableArgb.size >= frameSize) {
            reusableArgb
        } else {
            IntArray(frameSize)
        }

        var src = 0
        for (i in 0 until frameSize) {
            val r = rgba[src].toInt() and 0xFF
            val g = rgba[src + 1].toInt() and 0xFF
            val b = rgba[src + 2].toInt() and 0xFF
            val a = rgba[src + 3].toInt() and 0xFF
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            src += 4
        }
        return out
    }

    /**
     * Converts [data] of [format] into an ARGB_8888 [Bitmap] reusing buffers when provided.
     */
    fun toBitmap(
        data: ByteArray,
        width: Int,
        height: Int,
        format: UvcDecodedPixelFormat,
        buffers: UvcReusableConversionBuffers? = null
    ): Bitmap {
        val pixelCount = width * height
        val scratchArgb = buffers?.acquireArgbBuffer(pixelCount)
        val pixels = when (format) {
            UvcDecodedPixelFormat.NV21 -> nv21ToArgbPixels(data, width, height, scratchArgb)
            UvcDecodedPixelFormat.RGBA -> rgbaToArgbPixels(data, width, height, scratchArgb)
            UvcDecodedPixelFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported pixel format: $format")
        }
        val bitmap = buffers?.acquireBitmap(width, height)
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }
}
