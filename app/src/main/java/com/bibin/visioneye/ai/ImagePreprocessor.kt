package com.bibin.visioneye.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.min

private fun clearBuffer(buffer: Buffer) {
    buffer.clear()
}

private fun boundBuffer(buffer: Buffer, limit: Int) {
    buffer.position(0)
    buffer.limit(limit)
}

/**
 * Tensor packing implementation strategy for Float32 RGB input preparation.
 */
enum class TensorPackingStrategy(val displayName: String) {
    /**
     * Original M1.3A scalar packing (3-pass NCHW traversal with per-element `ByteBuffer.putFloat`).
     * Retained as deterministic reference baseline and developer A/B benchmark candidate.
     */
    REFERENCE_SCALAR("Original scalar ByteBuffer.putFloat"),

    /**
     * Optimized M1.3B packing: single-pass pixel traversal, 256-entry Float32 normalization LUT,
     * reusable FloatArray, and bulk `FloatBuffer.put` into a reusable direct native-order ByteBuffer.
     */
    OPTIMIZED_BULK("Optimized 1-pass LUT + FloatArray + bulk FloatBuffer")
}

/**
 * Result of comparing two prepared Float32 input tensor buffers element-by-element.
 */
data class TensorEquivalenceResult(
    val elementCount: Int,
    val byteCountA: Int,
    val byteCountB: Int,
    val isBitwiseEqual: Boolean,
    val maxAbsDiff: Float,
    val mismatchedElements: Int
)

/**
 * Reusable scratch buffers for zero-allocation tensor preparation owned by a single detector
 * instance (or explicitly synchronized preprocessing context).
 *
 * At 640x640 RGB Float32:
 * - `pixelArray`: 409,600 ints = 1,638,400 bytes (~1.56 MiB)
 * - `floatArray`: 1,228,800 floats = 4,915,200 bytes (~4.69 MiB)
 * - `byteBuffer`: 4,915,200 bytes direct native-order buffer (~4.69 MiB)
 *
 * Not thread-safe on its own; callers must guard access with the owning detector's inference lock.
 */
class TensorPreparationScratchBuffers {
    var pixelArray: IntArray? = null
        private set
    var floatArray: FloatArray? = null
        private set
    var byteBuffer: ByteBuffer? = null
        private set

    private var cachedFloatViewSource: ByteBuffer? = null
    private var cachedFloatView: FloatBuffer? = null
    private var cachedFloatViewOrder: ByteOrder? = null

    var lastPixelExtractionNs: Long = 0L
        internal set
    var lastRgbNormalizeAndPackNs: Long = 0L
        internal set
    var lastBulkBufferTransferNs: Long = 0L
        internal set

    fun ensurePixelArray(pixelCount: Int): IntArray {
        require(pixelCount > 0) { "pixelCount must be positive, got $pixelCount" }
        val existing = pixelArray
        if (existing != null && existing.size >= pixelCount) {
            return existing
        }
        return IntArray(pixelCount).also { pixelArray = it }
    }

    fun ensureFloatArray(floatCount: Int): FloatArray {
        require(floatCount > 0) { "floatCount must be positive, got $floatCount" }
        val existing = floatArray
        if (existing != null && existing.size >= floatCount) {
            return existing
        }
        return FloatArray(floatCount).also { floatArray = it }
    }

    fun ensureDirectByteBuffer(requiredBytes: Int): ByteBuffer {
        require(requiredBytes > 0) { "requiredBytes must be positive, got $requiredBytes" }
        val existing = byteBuffer
        if (existing != null &&
            existing.isDirect &&
            !existing.isReadOnly &&
            existing.capacity() >= requiredBytes
        ) {
            if (existing.order() != ByteOrder.nativeOrder()) {
                existing.order(ByteOrder.nativeOrder())
                invalidateFloatView()
            }
            return existing
        }
        invalidateFloatView()
        return ByteBuffer.allocateDirect(requiredBytes).apply {
            order(ByteOrder.nativeOrder())
        }.also {
            byteBuffer = it
        }
    }

    internal fun obtainFloatBufferView(buffer: ByteBuffer): FloatBuffer {
        val nativeOrder = ByteOrder.nativeOrder()
        if (buffer.order() != nativeOrder) {
            buffer.order(nativeOrder)
        }
        val existingView = cachedFloatView
        if (cachedFloatViewSource === buffer &&
            existingView != null &&
            cachedFloatViewOrder == nativeOrder
        ) {
            clearBuffer(existingView)
            return existingView
        }
        // Create view over full buffer capacity [0, capacity)
        clearBuffer(buffer)
        return buffer.asFloatBuffer().also { view ->
            cachedFloatViewSource = buffer
            cachedFloatView = view
            cachedFloatViewOrder = nativeOrder
        }
    }

    private fun invalidateFloatView() {
        cachedFloatViewSource = null
        cachedFloatView = null
        cachedFloatViewOrder = null
    }

    fun resetLastTimings() {
        lastPixelExtractionNs = 0L
        lastRgbNormalizeAndPackNs = 0L
        lastBulkBufferTransferNs = 0L
    }

    fun estimatedFloatScratchBytes(): Long =
        (floatArray?.size?.toLong() ?: 0L) * Float.SIZE_BYTES.toLong()

    fun estimatedTotalScratchBytes(): Long {
        val pxBytes = (pixelArray?.size?.toLong() ?: 0L) * Int.SIZE_BYTES.toLong()
        val flBytes = estimatedFloatScratchBytes()
        val bufBytes = byteBuffer?.capacity()?.toLong() ?: 0L
        return pxBytes + flBytes + bufBytes
    }

    fun clear() {
        pixelArray = null
        floatArray = null
        byteBuffer = null
        invalidateFloatView()
        resetLastTimings()
    }
}

/**
 * Coordinate mapping metadata preserving letterbox scale and padding transformations.
 *
 * Enables converting model bounding boxes in `[0, targetWidth]` and `[0, targetHeight]`
 * back to normalized `[0.0, 1.0]` coordinates relative to the upright camera image.
 *
 * @property scale Uniform scale factor applied to the original image.
 * @property padX Horizontal padding (in pixels) added to each side to center the image.
 * @property padY Vertical padding (in pixels) added to top and bottom to center the image.
 * @property originalWidth Width of the upright camera image before letterboxing.
 * @property originalHeight Height of the upright camera image before letterboxing.
 * @property targetWidth Target input width expected by the detector (e.g., 640).
 * @property targetHeight Target input height expected by the detector (e.g., 640).
 */
data class LetterboxTransform(
    val scale: Float,
    val padX: Float,
    val padY: Float,
    val originalWidth: Int,
    val originalHeight: Int,
    val targetWidth: Int,
    val targetHeight: Int
) {
    /**
     * Converts a box defined by center X/Y and width/height in model input space
     * back to a normalized [BoundingBox] on the original upright frame.
     */
    fun mapBoxToNormalized(cx: Float, cy: Float, width: Float, height: Float): BoundingBox {
        // Remove letterbox padding and rescale
        val left = (cx - width / 2f - padX) / scale
        val top = (cy - height / 2f - padY) / scale
        val right = (cx + width / 2f - padX) / scale
        val bottom = (cy + height / 2f - padY) / scale

        // Normalize to [0.0, 1.0] and clamp to frame boundaries
        return BoundingBox(
            left = (left / originalWidth).coerceIn(0f, 1f),
            top = (top / originalHeight).coerceIn(0f, 1f),
            right = (right / originalWidth).coerceIn(0f, 1f),
            bottom = (bottom / originalHeight).coerceIn(0f, 1f)
        )
    }
}

/**
 * Utilities for image preprocessing (sensor rotation, aspect-ratio letterboxing,
 * RGB channel extraction, normalization, and planar NCHW Float32 tensor conversion).
 */
object ImagePreprocessor {

    /**
     * Exact IEEE-754 Float32 normalization lookup table matching `channel / 255.0f`
     * for all 8-bit unsigned channel values `0..255`.
     */
    private val NORMALIZATION_LUT = FloatArray(256) { value -> value / 255.0f }

    /**
     * Rotates [source] by the camera sensor's [orientationDegrees].
     *
     * Rotation Handling:
     * CameraX frames arrive in the camera sensor's native orientation (typically 90°
     * clockwise for rear cameras in portrait mode). We apply an affine rotation matrix
     * before letterboxing so that YOLO inference and bounding boxes align upright with
     * the physical phone screen and user viewpoint.
     */
    fun rotateBitmap(source: Bitmap, orientationDegrees: Int): Bitmap {
        if (orientationDegrees == 0) return source
        val matrix = Matrix().apply { postRotate(orientationDegrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    /**
     * Scales and letterboxes [uprightBitmap] to [targetWidth] x [targetHeight]
     * preserving aspect ratio and padding empty borders with neutral gray (RGB 114, 114, 114).
     *
     * @return Pair containing the letterboxed ARGB_8888 bitmap and the [LetterboxTransform]
     *         needed to unmap output coordinates.
     */
    fun letterbox(
        uprightBitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int
    ): Pair<Bitmap, LetterboxTransform> {
        require(targetWidth > 0 && targetHeight > 0) {
            "Target dimensions must be positive, got ${targetWidth}x$targetHeight"
        }
        val origW = uprightBitmap.width.toFloat()
        val origH = uprightBitmap.height.toFloat()

        val scale = min(targetWidth / origW, targetHeight / origH)
        val scaledW = origW * scale
        val scaledH = origH * scale

        val padX = (targetWidth - scaledW) / 2f
        val padY = (targetHeight - scaledH) / 2f

        val outputBitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outputBitmap)
        // Neutral gray fill standard for YOLO letterbox preprocessing
        canvas.drawColor(Color.rgb(114, 114, 114))

        val destRect = RectF(padX, padY, padX + scaledW, padY + scaledH)
        canvas.drawBitmap(uprightBitmap, null, destRect, null)

        val transform = LetterboxTransform(
            scale = scale,
            padX = padX,
            padY = padY,
            originalWidth = uprightBitmap.width,
            originalHeight = uprightBitmap.height,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        )

        return Pair(outputBitmap, transform)
    }

    /**
     * Packs an array of ARGB_8888 [pixels] into a native-ordered Float32 [ByteBuffer]
     * matching the specified [layout] with values normalized to [0.0f, 1.0f].
     *
     * In [TensorLayout.NCHW] (planar):
     * The buffer is packed channel-by-channel:
     * - First `width * height` floats: All Red channel values
     * - Next `width * height` floats: All Green channel values
     * - Final `width * height` floats: All Blue channel values
     *
     * In [TensorLayout.NHWC] (interleaved):
     * Each pixel is packed as `R, G, B`.
     *
     * RGB Channel Extraction (alpha ignored):
     * - Red: `(pixel ushr 16) and 0xFF`
     * - Green: `(pixel ushr 8) and 0xFF`
     * - Blue: `pixel and 0xFF`
     *
     * @param pixels Array of packed 32-bit ARGB integer pixels.
     * @param width Width of the image in pixels (must be > 0).
     * @param height Height of the image in pixels (must be > 0).
     * @param layout Memory ordering ([TensorLayout.NCHW] or [TensorLayout.NHWC]).
     * @param targetBuffer Optional pre-allocated writable direct buffer for reuse.
     * @param strategy Tensor packing implementation ([TensorPackingStrategy.OPTIMIZED_BULK] default).
     * @param scratchBuffers Optional caller-owned reusable scratch context (no global mutable state).
     * @return Direct native-order Float32 [ByteBuffer] with `position == 0` and
     *         `limit == width * height * 3 * Float.SIZE_BYTES`.
     */
    fun packPixelsToFloatBuffer(
        pixels: IntArray,
        width: Int,
        height: Int,
        layout: TensorLayout = TensorLayout.NCHW,
        targetBuffer: ByteBuffer? = null,
        strategy: TensorPackingStrategy = TensorPackingStrategy.OPTIMIZED_BULK,
        scratchBuffers: TensorPreparationScratchBuffers? = null
    ): ByteBuffer {
        require(width > 0 && height > 0) {
            "Image dimensions must be positive, got ${width}x$height"
        }
        val pixelCountLong = width.toLong() * height.toLong()
        require(pixelCountLong <= Int.MAX_VALUE.toLong()) {
            "Image pixel count overflows Int: ${width}x$height"
        }
        val pixelCount = pixelCountLong.toInt()
        require(pixels.size >= pixelCount) {
            "Insufficient pixel array length: expected at least $pixelCount for ${width}x$height, got ${pixels.size}"
        }
        val floatCountLong = pixelCountLong * 3L
        require(floatCountLong <= Int.MAX_VALUE.toLong()) {
            "Tensor float count overflows Int: ${width}x$height"
        }
        val floatCount = floatCountLong.toInt()
        val requiredBytesLong = floatCountLong * Float.SIZE_BYTES.toLong()
        require(requiredBytesLong <= Int.MAX_VALUE.toLong()) {
            "Tensor byte count overflows Int: ${width}x$height"
        }
        val requiredBytes = requiredBytesLong.toInt()

        val buffer = when {
            targetBuffer != null && !targetBuffer.isReadOnly && targetBuffer.capacity() >= requiredBytes -> {
                targetBuffer
            }
            scratchBuffers != null -> {
                scratchBuffers.ensureDirectByteBuffer(requiredBytes)
            }
            else -> {
                ByteBuffer.allocateDirect(requiredBytes).apply { order(ByteOrder.nativeOrder()) }
            }
        }

        when (strategy) {
            TensorPackingStrategy.REFERENCE_SCALAR -> {
                packPixelsReferenceScalar(
                    pixels = pixels,
                    pixelCount = pixelCount,
                    requiredBytes = requiredBytes,
                    layout = layout,
                    buffer = buffer,
                    scratchBuffers = scratchBuffers
                )
            }
            TensorPackingStrategy.OPTIMIZED_BULK -> {
                packPixelsOptimizedBulk(
                    pixels = pixels,
                    pixelCount = pixelCount,
                    floatCount = floatCount,
                    requiredBytes = requiredBytes,
                    layout = layout,
                    buffer = buffer,
                    scratchBuffers = scratchBuffers
                )
            }
        }

        return buffer
    }

    private fun packPixelsReferenceScalar(
        pixels: IntArray,
        pixelCount: Int,
        requiredBytes: Int,
        layout: TensorLayout,
        buffer: ByteBuffer,
        scratchBuffers: TensorPreparationScratchBuffers?
    ) {
        val packStartNs = System.nanoTime()
        clearBuffer(buffer)
        buffer.order(ByteOrder.nativeOrder())

        when (layout) {
            TensorLayout.NCHW -> {
                // Original 3-pass planar traversal with per-element Float32 writes
                for (p in 0 until pixelCount) {
                    val r = ((pixels[p] shr 16) and 0xFF) / 255.0f
                    buffer.putFloat(r)
                }
                for (p in 0 until pixelCount) {
                    val g = ((pixels[p] shr 8) and 0xFF) / 255.0f
                    buffer.putFloat(g)
                }
                for (p in 0 until pixelCount) {
                    val b = (pixels[p] and 0xFF) / 255.0f
                    buffer.putFloat(b)
                }
            }
            TensorLayout.NHWC -> {
                for (p in 0 until pixelCount) {
                    val pixel = pixels[p]
                    buffer.putFloat(((pixel shr 16) and 0xFF) / 255.0f)
                    buffer.putFloat(((pixel shr 8) and 0xFF) / 255.0f)
                    buffer.putFloat((pixel and 0xFF) / 255.0f)
                }
            }
        }

        boundBuffer(buffer, requiredBytes)
        val packEndNs = System.nanoTime()
        scratchBuffers?.lastRgbNormalizeAndPackNs = (packEndNs - packStartNs).coerceAtLeast(0L)
        scratchBuffers?.lastBulkBufferTransferNs = 0L
    }

    private fun packPixelsOptimizedBulk(
        pixels: IntArray,
        pixelCount: Int,
        floatCount: Int,
        requiredBytes: Int,
        layout: TensorLayout,
        buffer: ByteBuffer,
        scratchBuffers: TensorPreparationScratchBuffers?
    ) {
        val packStartNs = System.nanoTime()
        val floats = scratchBuffers?.ensureFloatArray(floatCount) ?: FloatArray(floatCount)
        val lut = NORMALIZATION_LUT

        when (layout) {
            TensorLayout.NCHW -> {
                // Single-pass pixel traversal into planar Red, Green, Blue regions
                val gOffset = pixelCount
                val bOffset = pixelCount * 2
                for (i in 0 until pixelCount) {
                    val pixel = pixels[i]
                    floats[i] = lut[(pixel ushr 16) and 0xFF]
                    floats[gOffset + i] = lut[(pixel ushr 8) and 0xFF]
                    floats[bOffset + i] = lut[pixel and 0xFF]
                }
            }
            TensorLayout.NHWC -> {
                // Single-pass pixel traversal into interleaved R, G, B order
                var outIdx = 0
                for (i in 0 until pixelCount) {
                    val pixel = pixels[i]
                    floats[outIdx++] = lut[(pixel ushr 16) and 0xFF]
                    floats[outIdx++] = lut[(pixel ushr 8) and 0xFF]
                    floats[outIdx++] = lut[pixel and 0xFF]
                }
            }
        }

        val transferStartNs = System.nanoTime()
        clearBuffer(buffer)
        if (buffer.order() != ByteOrder.nativeOrder()) {
            buffer.order(ByteOrder.nativeOrder())
        }
        val floatView = if (scratchBuffers != null) {
            scratchBuffers.obtainFloatBufferView(buffer)
        } else {
            buffer.asFloatBuffer()
        }
        clearBuffer(floatView)
        floatView.put(floats, 0, floatCount)
        boundBuffer(buffer, requiredBytes)
        val transferEndNs = System.nanoTime()

        scratchBuffers?.lastRgbNormalizeAndPackNs = (transferStartNs - packStartNs).coerceAtLeast(0L)
        scratchBuffers?.lastBulkBufferTransferNs = (transferEndNs - transferStartNs).coerceAtLeast(0L)
    }

    /**
     * Converts an ARGB_8888 letterboxed [bitmap] into a native-ordered Float32 [ByteBuffer]
     * formatted as [layout] (default: planar NCHW) with pixel values normalized to [0.0f, 1.0f].
     *
     * Reuses [targetBuffer], [reusablePixelArray], and optional caller-owned [scratchBuffers]
     * to prevent per-frame GC allocations.
     */
    fun bitmapToFloatBuffer(
        bitmap: Bitmap,
        layout: TensorLayout = TensorLayout.NCHW,
        targetBuffer: ByteBuffer? = null,
        reusablePixelArray: IntArray? = null,
        strategy: TensorPackingStrategy = TensorPackingStrategy.OPTIMIZED_BULK,
        scratchBuffers: TensorPreparationScratchBuffers? = null
    ): ByteBuffer {
        require(!bitmap.isRecycled) { "Cannot extract tensor from recycled bitmap" }
        val width = bitmap.width
        val height = bitmap.height
        require(width > 0 && height > 0) {
            "Bitmap dimensions must be positive, got ${width}x$height"
        }
        val pixelCountLong = width.toLong() * height.toLong()
        require(pixelCountLong <= Int.MAX_VALUE.toLong()) {
            "Bitmap pixel count overflows Int: ${width}x$height"
        }
        val totalPixels = pixelCountLong.toInt()

        val extractStartNs = System.nanoTime()
        val pixels = when {
            reusablePixelArray != null && reusablePixelArray.size >= totalPixels -> reusablePixelArray
            scratchBuffers != null -> scratchBuffers.ensurePixelArray(totalPixels)
            else -> IntArray(totalPixels)
        }
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val extractEndNs = System.nanoTime()
        scratchBuffers?.lastPixelExtractionNs = (extractEndNs - extractStartNs).coerceAtLeast(0L)

        return packPixelsToFloatBuffer(
            pixels = pixels,
            width = width,
            height = height,
            layout = layout,
            targetBuffer = targetBuffer,
            strategy = strategy,
            scratchBuffers = scratchBuffers
        )
    }

    /**
     * Compares two prepared Float32 tensor [ByteBuffer]s without mutating their positions or limits.
     */
    fun compareTensorBuffers(a: ByteBuffer, b: ByteBuffer): TensorEquivalenceResult {
        val dupA = a.duplicate().order(a.order())
        val dupB = b.duplicate().order(b.order())
        val bytesA = dupA.remaining()
        val bytesB = dupB.remaining()
        require(bytesA % Float.SIZE_BYTES == 0 && bytesB % Float.SIZE_BYTES == 0) {
            "Tensor buffers must contain whole Float32 elements: bytesA=$bytesA, bytesB=$bytesB"
        }
        if (bytesA != bytesB) {
            val maxElems = maxOf(bytesA, bytesB) / Float.SIZE_BYTES
            return TensorEquivalenceResult(
                elementCount = maxElems,
                byteCountA = bytesA,
                byteCountB = bytesB,
                isBitwiseEqual = false,
                maxAbsDiff = Float.POSITIVE_INFINITY,
                mismatchedElements = maxElems
            )
        }

        val floatA = dupA.asFloatBuffer()
        val floatB = dupB.asFloatBuffer()
        val count = floatA.remaining()
        var bitwiseEqual = true
        var maxDiff = 0f
        var mismatched = 0

        for (i in 0 until count) {
            val va = floatA.get(i)
            val vb = floatB.get(i)
            if (java.lang.Float.floatToRawIntBits(va) != java.lang.Float.floatToRawIntBits(vb)) {
                bitwiseEqual = false
                mismatched++
                val diff = abs(va - vb)
                if (diff > maxDiff) maxDiff = diff
            }
        }

        return TensorEquivalenceResult(
            elementCount = count,
            byteCountA = bytesA,
            byteCountB = bytesB,
            isBitwiseEqual = bitwiseEqual,
            maxAbsDiff = maxDiff,
            mismatchedElements = mismatched
        )
    }
}
