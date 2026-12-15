package com.bibin.visioneye.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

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
        if (!cx.isFinite() || !cy.isFinite() || !width.isFinite() || !height.isFinite() ||
            width <= 0f || height <= 0f || scale <= 0f || originalWidth <= 0 || originalHeight <= 0
        ) {
            return BoundingBox(0f, 0f, 0f, 0f)
        }

        // Remove letterbox padding and rescale back to upright source image coordinates
        val left = (cx - width / 2f - padX) / scale
        val top = (cy - height / 2f - padY) / scale
        val right = (cx + width / 2f - padX) / scale
        val bottom = (cy + height / 2f - padY) / scale

        val normLeft = (left / originalWidth).coerceIn(0f, 1f)
        val normTop = (top / originalHeight).coerceIn(0f, 1f)
        val normRight = (right / originalWidth).coerceIn(normLeft, 1f)
        val normBottom = (bottom / originalHeight).coerceIn(normTop, 1f)

        return BoundingBox(
            left = normLeft,
            top = normTop,
            right = normRight,
            bottom = normBottom
        )
    }
}

/**
 * Utilities for image preprocessing (sensor rotation, aspect-ratio letterboxing,
 * RGB channel extraction, normalization, and planar NCHW Float32 tensor conversion).
 */
object ImagePreprocessor {

    /**
     * Exact precomputed [0..255] -> [0.0f..1.0f] lookup table matching `channel / 255.0f`.
     * Eliminates per-pixel integer-to-float conversion and division without altering IEEE-754 output.
     */
    internal val BYTE_TO_NORM_FLOAT: FloatArray = FloatArray(256) { it / 255.0f }

    /**
     * Pure-Kotlin geometry calculation computing upright source dimensions after [orientationDegrees]
     * and the aspect-ratio-preserving [LetterboxTransform] into [targetWidth] x [targetHeight].
     */
    fun computeRotateAndLetterboxTransform(
        sourceWidth: Int,
        sourceHeight: Int,
        orientationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int
    ): LetterboxTransform {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return LetterboxTransform(
                scale = 0f,
                padX = 0f,
                padY = 0f,
                originalWidth = 0,
                originalHeight = 0,
                targetWidth = targetWidth.coerceAtLeast(0),
                targetHeight = targetHeight.coerceAtLeast(0)
            )
        }
        val normalizedDegrees = ((orientationDegrees % 360) + 360) % 360
        val swapsAxes = normalizedDegrees == 90 || normalizedDegrees == 270
        val uprightWidth = if (swapsAxes) sourceHeight else sourceWidth
        val uprightHeight = if (swapsAxes) sourceWidth else sourceHeight

        val scale = min(targetWidth / uprightWidth.toFloat(), targetHeight / uprightHeight.toFloat())
        val scaledW = uprightWidth * scale
        val scaledH = uprightHeight * scale
        val padX = (targetWidth - scaledW) / 2f
        val padY = (targetHeight - scaledH) / 2f

        return LetterboxTransform(
            scale = scale,
            padX = padX,
            padY = padY,
            originalWidth = uprightWidth,
            originalHeight = uprightHeight,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        )
    }

    /**
     * Single-pass sensor rotation + aspect-ratio scaling + letterbox padding directly into a
     * reusable [targetWidth] x [targetHeight] ARGB_8888 bitmap, eliminating intermediate rotated
     * full-resolution Bitmap allocations.
     *
     * Never recycles [source]. Always clears all destination pixels with neutral gray (114, 114, 114)
     * before drawing so prior frame content of different dimensions or rotation cannot survive.
     */
    fun rotateAndLetterbox(
        source: Bitmap,
        orientationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int,
        reusableBitmap: Bitmap? = null,
        reusableCanvas: Canvas? = null,
        reusableMatrix: Matrix? = null,
        reusableBoundsRect: RectF? = null,
        reusablePaint: Paint? = null
    ): Pair<Bitmap, LetterboxTransform> {
        val srcW = source.width
        val srcH = source.height
        val normalizedDegrees = ((orientationDegrees % 360) + 360) % 360

        val matrix = (reusableMatrix ?: Matrix()).apply { reset() }
        val transform: LetterboxTransform

        if (normalizedDegrees == 0 || normalizedDegrees == 90 ||
            normalizedDegrees == 180 || normalizedDegrees == 270
        ) {
            transform = computeRotateAndLetterboxTransform(
                sourceWidth = srcW,
                sourceHeight = srcH,
                orientationDegrees = normalizedDegrees,
                targetWidth = targetWidth,
                targetHeight = targetHeight
            )
            when (normalizedDegrees) {
                90 -> {
                    matrix.postRotate(90f)
                    matrix.postTranslate(srcH.toFloat(), 0f)
                }
                180 -> {
                    matrix.postRotate(180f)
                    matrix.postTranslate(srcW.toFloat(), srcH.toFloat())
                }
                270 -> {
                    matrix.postRotate(270f)
                    matrix.postTranslate(0f, srcW.toFloat())
                }
            }
        } else {
            matrix.postRotate(normalizedDegrees.toFloat())
            val bounds = (reusableBoundsRect ?: RectF()).apply {
                set(0f, 0f, srcW.toFloat(), srcH.toFloat())
            }
            matrix.mapRect(bounds)
            val uprightW = bounds.width().roundToInt().coerceAtLeast(1)
            val uprightH = bounds.height().roundToInt().coerceAtLeast(1)
            matrix.postTranslate(-bounds.left, -bounds.top)
            transform = computeRotateAndLetterboxTransform(
                sourceWidth = uprightW,
                sourceHeight = uprightH,
                orientationDegrees = 0,
                targetWidth = targetWidth,
                targetHeight = targetHeight
            )
        }

        matrix.postScale(transform.scale, transform.scale)
        matrix.postTranslate(transform.padX, transform.padY)

        val (outputBitmap, canvas) = resolveLetterboxDestination(
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            reusableBitmap = reusableBitmap,
            reusableCanvas = reusableCanvas
        )
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(source, matrix, reusablePaint)
        return Pair(outputBitmap, transform)
    }

    private fun resolveLetterboxDestination(
        targetWidth: Int,
        targetHeight: Int,
        reusableBitmap: Bitmap?,
        reusableCanvas: Canvas?
    ): Pair<Bitmap, Canvas> {
        val canReuseBitmap = reusableBitmap != null &&
            !reusableBitmap.isRecycled &&
            reusableBitmap.isMutable &&
            reusableBitmap.width == targetWidth &&
            reusableBitmap.height == targetHeight &&
            reusableBitmap.config == Bitmap.Config.ARGB_8888

        val outputBitmap = if (canReuseBitmap) {
            reusableBitmap
        } else {
            Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        }
        val canvas = if (canReuseBitmap && reusableCanvas != null) {
            reusableCanvas
        } else {
            Canvas(outputBitmap)
        }
        return Pair(outputBitmap, canvas)
    }

    /**
     * Rotates [source] by the camera sensor's [orientationDegrees].
     *
     * Rotation Handling:
     * CameraX frames arrive in the camera sensor's native orientation (typically 90°
     * clockwise for rear cameras in portrait mode). We apply an affine rotation matrix
     * before letterboxing so that YOLO inference and bounding boxes align upright with
     * the physical phone screen and user viewpoint.
     */
    fun rotateBitmap(
        source: Bitmap,
        orientationDegrees: Int,
        reusableMatrix: Matrix? = null
    ): Bitmap {
        if (orientationDegrees == 0) return source
        val matrix = (reusableMatrix ?: Matrix()).apply {
            reset()
            postRotate(orientationDegrees.toFloat())
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    /**
     * Scales and letterboxes [uprightBitmap] to [targetWidth] x [targetHeight]
     * preserving aspect ratio and padding empty borders with neutral gray (RGB 114, 114, 114).
     *
     * Optionally reuses [reusableBitmap], [reusableCanvas], and [reusableDestRect] when serialized
     * by caller to avoid per-frame Bitmap/Canvas heap churn.
     *
     * @return Pair containing the letterboxed ARGB_8888 bitmap and the [LetterboxTransform]
     *         needed to unmap output coordinates.
     */
    fun letterbox(
        uprightBitmap: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        reusableBitmap: Bitmap? = null,
        reusableCanvas: Canvas? = null,
        reusableDestRect: RectF? = null
    ): Pair<Bitmap, LetterboxTransform> {
        val transform = computeRotateAndLetterboxTransform(
            sourceWidth = uprightBitmap.width,
            sourceHeight = uprightBitmap.height,
            orientationDegrees = 0,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        )
        val scaledW = uprightBitmap.width * transform.scale
        val scaledH = uprightBitmap.height * transform.scale

        val (outputBitmap, canvas) = resolveLetterboxDestination(
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            reusableBitmap = reusableBitmap,
            reusableCanvas = reusableCanvas
        )
        // Neutral gray fill overwrites all border/stale pixels before drawing scaled frame
        canvas.drawColor(Color.rgb(114, 114, 114))

        val destRect = (reusableDestRect ?: RectF()).apply {
            set(transform.padX, transform.padY, transform.padX + scaledW, transform.padY + scaledH)
        }
        canvas.drawBitmap(uprightBitmap, null, destRect, null)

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
     * RGB Channel Extraction:
     * - Red: `(pixel shr 16) and 0xFF`
     * - Green: `(pixel shr 8) and 0xFF`
     * - Blue: `pixel and 0xFF`
     *
     * @param pixels Array of packed 32-bit ARGB integer pixels.
     * @param width Width of the image in pixels.
     * @param height Height of the image in pixels.
     * @param layout Memory ordering ([TensorLayout.NCHW] or [TensorLayout.NHWC]).
     * @param targetBuffer Optional pre-allocated direct buffer for reuse.
     * @return Rewound Float32 [ByteBuffer] ready for TFLite inference.
     */
    fun packPixelsToFloatBuffer(
        pixels: IntArray,
        width: Int,
        height: Int,
        layout: TensorLayout = TensorLayout.NCHW,
        targetBuffer: ByteBuffer? = null
    ): ByteBuffer {
        val totalPixels = width * height
        val requiredBytes = 1 * 3 * totalPixels * 4 // [1, 3, H, W] * 4 bytes per float

        val buffer = if (targetBuffer != null && targetBuffer.capacity() >= requiredBytes) {
            targetBuffer.apply { clear() }
        } else {
            ByteBuffer.allocateDirect(requiredBytes).apply { order(ByteOrder.nativeOrder()) }
        }

        val lut = BYTE_TO_NORM_FLOAT
        when (layout) {
            TensorLayout.NCHW -> {
                // Planar memory layout: All R values, then all G values, then all B values
                // Channel 0: Red
                for (p in 0 until totalPixels) {
                    buffer.putFloat(lut[(pixels[p] shr 16) and 0xFF])
                }

                // Channel 1: Green
                for (p in 0 until totalPixels) {
                    buffer.putFloat(lut[(pixels[p] shr 8) and 0xFF])
                }

                // Channel 2: Blue
                for (p in 0 until totalPixels) {
                    buffer.putFloat(lut[pixels[p] and 0xFF])
                }
            }
            TensorLayout.NHWC -> {
                // Interleaved memory layout: R, G, B, R, G, B...
                for (p in 0 until totalPixels) {
                    val pixel = pixels[p]
                    buffer.putFloat(lut[(pixel shr 16) and 0xFF])
                    buffer.putFloat(lut[(pixel shr 8) and 0xFF])
                    buffer.putFloat(lut[pixel and 0xFF])
                }
            }
        }

        buffer.flip()
        return buffer
    }

    /**
     * Converts an ARGB_8888 letterboxed [bitmap] into a native-ordered Float32 [ByteBuffer]
     * formatted as [layout] (default: planar NCHW) with pixel values normalized to [0.0f, 1.0f].
     *
     * Reuses [targetBuffer] and [reusablePixelArray] when supplied to prevent per-frame GC allocations.
     */
    fun bitmapToFloatBuffer(
        bitmap: Bitmap,
        layout: TensorLayout = TensorLayout.NCHW,
        targetBuffer: ByteBuffer? = null,
        reusablePixelArray: IntArray? = null
    ): ByteBuffer {
        val width = bitmap.width
        val height = bitmap.height
        val totalPixels = width * height

        val pixels = if (reusablePixelArray != null && reusablePixelArray.size >= totalPixels) {
            reusablePixelArray
        } else {
            IntArray(totalPixels)
        }

        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return packPixelsToFloatBuffer(
            pixels = pixels,
            width = width,
            height = height,
            layout = layout,
            targetBuffer = targetBuffer
        )
    }
}
