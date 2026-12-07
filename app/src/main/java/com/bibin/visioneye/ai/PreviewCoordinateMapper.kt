package com.bibin.visioneye.ai

import kotlin.math.max
import kotlin.math.min

/**
 * Pixel coordinates of a bounding box projected onto the display view.
 *
 * Coordinates may extend beyond the display bounds if the camera stream
 * is center-cropped by [androidx.camera.view.PreviewView.ScaleType.FILL_CENTER].
 *
 * @property left Left edge in view pixel coordinates.
 * @property top Top edge in view pixel coordinates.
 * @property right Right edge in view pixel coordinates.
 * @property bottom Bottom edge in view pixel coordinates.
 */
data class ViewRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/**
 * Preview aspect-ratio scaling behavior shared between video surface containers and [DetectionOverlay].
 */
enum class PreviewScaleMode {
    /** CameraX PreviewView FILL_CENTER: preserves aspect ratio and center-crops excess edges. */
    FILL_CENTER,

    /** Fit entire video frame inside view bounds preserving aspect ratio (letterbox/pillarbox). */
    FIT_CENTER
}

/**
 * Isolated utility that projects normalized [BoundingBox] coordinates [0.0, 1.0] from
 * the camera sensor's upright coordinate space into actual display view pixel space.
 */
object PreviewCoordinateMapper {

    /**
     * Projects a normalized [BoundingBox] into display view pixel space under [scaleMode].
     *
     * @param box Normalized bounding box with coordinates in [0.0, 1.0].
     * @param viewWidth Display view width in pixels.
     * @param viewHeight Display view height in pixels.
     * @param streamWidth Upright camera stream width (e.g. 480 or 640 or 1280).
     * @param streamHeight Upright camera stream height (e.g. 640 or 480 or 720).
     * @param scaleMode Whether preview crops ([PreviewScaleMode.FILL_CENTER]) or fits ([PreviewScaleMode.FIT_CENTER]).
     * @param preserveSourceAspect When true, preserves exact upright [streamWidth] x [streamHeight] orientation
     *        (e.g., landscape 640x480 / 1280x720 external USB webcam inside a portrait phone container).
     * @param isMirrored Flips horizontal coordinates when the displayed preview is horizontally mirrored.
     * @return [ViewRect] containing scaled, offset display pixel coordinates.
     */
    fun mapBoxToView(
        box: BoundingBox,
        viewWidth: Float,
        viewHeight: Float,
        streamWidth: Float = 480f,
        streamHeight: Float = 640f,
        scaleMode: PreviewScaleMode = PreviewScaleMode.FILL_CENTER,
        preserveSourceAspect: Boolean = false,
        isMirrored: Boolean = false
    ): ViewRect {
        if (viewWidth <= 0f || viewHeight <= 0f || streamWidth <= 0f || streamHeight <= 0f) {
            return ViewRect(0f, 0f, 0f, 0f)
        }

        val effectiveStreamW: Float
        val effectiveStreamH: Float
        if (preserveSourceAspect) {
            effectiveStreamW = streamWidth
            effectiveStreamH = streamHeight
        } else {
            // CameraX PreviewView rotates sensor dimensions to align with view orientation
            val isViewPortrait = viewHeight >= viewWidth
            effectiveStreamW = if (isViewPortrait) min(streamWidth, streamHeight) else max(streamWidth, streamHeight)
            effectiveStreamH = if (isViewPortrait) max(streamWidth, streamHeight) else min(streamWidth, streamHeight)
        }

        val viewAspect = viewWidth / viewHeight
        val streamAspect = effectiveStreamW / effectiveStreamH

        val scale: Float = when (scaleMode) {
            PreviewScaleMode.FILL_CENTER -> if (viewAspect > streamAspect) {
                viewWidth / effectiveStreamW
            } else {
                viewHeight / effectiveStreamH
            }
            PreviewScaleMode.FIT_CENTER -> if (viewAspect > streamAspect) {
                viewHeight / effectiveStreamH
            } else {
                viewWidth / effectiveStreamW
            }
        }

        val scaledW = effectiveStreamW * scale
        val scaledH = effectiveStreamH * scale
        val offsetX = (viewWidth - scaledW) / 2f
        val offsetY = (viewHeight - scaledH) / 2f

        val normLeft = if (isMirrored) (1f - box.right).coerceIn(0f, 1f) else box.left
        val normRight = if (isMirrored) (1f - box.left).coerceIn(0f, 1f) else box.right

        return ViewRect(
            left = normLeft * scaledW + offsetX,
            top = box.top * scaledH + offsetY,
            right = normRight * scaledW + offsetX,
            bottom = box.bottom * scaledH + offsetY
        )
    }

    /**
     * Projects a single normalized point (normX, normY) into view pixel coordinates.
     */
    fun mapPointToView(
        normX: Float,
        normY: Float,
        viewWidth: Float,
        viewHeight: Float,
        streamWidth: Float = 480f,
        streamHeight: Float = 640f,
        scaleMode: PreviewScaleMode = PreviewScaleMode.FILL_CENTER,
        preserveSourceAspect: Boolean = false,
        isMirrored: Boolean = false
    ): Pair<Float, Float> {
        val dummyBox = BoundingBox(left = normX, top = normY, right = normX, bottom = normY)
        val rect = mapBoxToView(
            box = dummyBox,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            streamWidth = streamWidth,
            streamHeight = streamHeight,
            scaleMode = scaleMode,
            preserveSourceAspect = preserveSourceAspect,
            isMirrored = isMirrored
        )
        return Pair(rect.left, rect.top)
    }
}
