package com.bibin.visioneye.fusion.decision

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.HorizontalPosition
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Configuration of normalized image-space spatial heuristics for M1.2A.
 *
 * NOTE: The central trapezoid defines a provisional image-space ROI in normalized `[0, 1]`
 * coordinates assuming an approximately upright forward camera view. It is NOT semantic
 * segmentation, does NOT verify walkable terrain, and is affected by phone tilt, mounting
 * height, and camera focal length.
 */
data class SpatialRoiConfig(
    val leftBoundary: Float = 0.33f,
    val rightBoundary: Float = 0.67f,
    val centralTrapezoidTopY: Float = 0.35f,
    val centralTrapezoidBottomY: Float = 1.00f,
    val centralTrapezoidTopLeftX: Float = 0.38f,
    val centralTrapezoidTopRightX: Float = 0.62f,
    val centralTrapezoidBottomLeftX: Float = 0.18f,
    val centralTrapezoidBottomRightX: Float = 0.82f,
    val edgeMargin: Float = 0.02f
)

/**
 * Deterministic spatial metrics computed for a single normalized bounding box.
 */
data class SpatialAssessment(
    val centerX: Float,
    val centerY: Float,
    val bottom: Float,
    val width: Float,
    val height: Float,
    val area: Float,
    val direction: HorizontalPosition,
    val centralRegionOverlap: Float,
    val leftSectorOverlap: Float,
    val centerSectorOverlap: Float,
    val rightSectorOverlap: Float,
    val clippedEdgeCount: Int,
    val isPartiallyVisible: Boolean,
    val isPeripheralEdge: Boolean
)

/**
 * Computes pure geometric spatial features in upright normalized `[0.0, 1.0]` image space.
 */
object SpatialAssessor {

    fun assess(
        box: BoundingBox,
        config: SpatialRoiConfig = SpatialRoiConfig()
    ): SpatialAssessment {
        val left = box.left.coerceIn(0f, 1f)
        val top = box.top.coerceIn(0f, 1f)
        val right = box.right.coerceIn(left, 1f)
        val bottom = box.bottom.coerceIn(top, 1f)

        val width = (right - left).coerceAtLeast(0f)
        val height = (bottom - top).coerceAtLeast(0f)
        val area = width * height
        val centerX = (left + right) * 0.5f
        val centerY = (top + bottom) * 0.5f

        val leftOverlap = intervalFraction(left, right, 0f, config.leftBoundary)
        val centerOverlap = intervalFraction(left, right, config.leftBoundary, config.rightBoundary)
        val rightOverlap = intervalFraction(left, right, config.rightBoundary, 1f)

        val trapezoidOverlap = computeTrapezoidOverlap(left, top, right, bottom, config)

        var clippedEdges = 0
        if (left <= config.edgeMargin) clippedEdges++
        if (right >= 1f - config.edgeMargin) clippedEdges++
        if (top <= config.edgeMargin) clippedEdges++
        if (bottom >= 1f - config.edgeMargin) clippedEdges++

        val baseDirection = HorizontalPosition.fromNormalizedX(
            normalizedX = centerX,
            leftBoundary = config.leftBoundary,
            rightBoundary = config.rightBoundary
        )

        // Wide objects overlapping strongly into the central forward region report CENTER
        // even if their geometric centroid sits slightly outside the 1/3 boundary.
        val resolvedDirection = if (
            trapezoidOverlap >= 0.45f &&
            centerX in (config.leftBoundary - 0.08f)..(config.rightBoundary + 0.08f)
        ) {
            HorizontalPosition.CENTER
        } else {
            baseDirection
        }

        val isPeripheralEdge = (centerX < 0.20f || centerX > 0.80f) && trapezoidOverlap < 0.10f

        return SpatialAssessment(
            centerX = centerX,
            centerY = centerY,
            bottom = bottom,
            width = width,
            height = height,
            area = area,
            direction = resolvedDirection,
            centralRegionOverlap = trapezoidOverlap,
            leftSectorOverlap = leftOverlap,
            centerSectorOverlap = centerOverlap,
            rightSectorOverlap = rightOverlap,
            clippedEdgeCount = clippedEdges,
            isPartiallyVisible = clippedEdges >= 1,
            isPeripheralEdge = isPeripheralEdge
        )
    }

    /**
     * Approximates intersection over box area + ROI width coverage against the lower central
     * trapezoid via 8 horizontal strips (fast, allocation-free).
     */
    private fun computeTrapezoidOverlap(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        config: SpatialRoiConfig
    ): Float {
        val boxW = right - left
        val boxH = bottom - top
        if (boxW <= 0f || boxH <= 0f) return 0f

        val yStart = max(top, config.centralTrapezoidTopY)
        val yEnd = min(bottom, config.centralTrapezoidBottomY)
        if (yEnd <= yStart) return 0f

        val roiSpanY = (config.centralTrapezoidBottomY - config.centralTrapezoidTopY).coerceAtLeast(1e-4f)
        val strips = 8
        val stripH = (yEnd - yStart) / strips
        var interArea = 0f
        var maxRoiWidthCoverage = 0f

        for (i in 0 until strips) {
            val yMid = yStart + (i + 0.5f) * stripH
            val t = ((yMid - config.centralTrapezoidTopY) / roiSpanY).coerceIn(0f, 1f)
            val trapLeft = config.centralTrapezoidTopLeftX +
                (config.centralTrapezoidBottomLeftX - config.centralTrapezoidTopLeftX) * t
            val trapRight = config.centralTrapezoidTopRightX +
                (config.centralTrapezoidBottomRightX - config.centralTrapezoidTopRightX) * t
            val interW = (min(right, trapRight) - max(left, trapLeft)).coerceAtLeast(0f)
            interArea += interW * stripH
            val trapW = (trapRight - trapLeft).coerceAtLeast(1e-4f)
            maxRoiWidthCoverage = max(maxRoiWidthCoverage, (interW / trapW).coerceIn(0f, 1f))
        }

        val boxFraction = (interArea / (boxW * boxH)).coerceIn(0f, 1f)
        // Use the stronger signal so both small objects fully inside the trapezoid and huge
        // wide nearby objects spanning across the trapezoid score high central overlap.
        return max(boxFraction, maxRoiWidthCoverage).coerceIn(0f, 1f)
    }

    private fun intervalFraction(aStart: Float, aEnd: Float, bStart: Float, bEnd: Float): Float {
        val len = (aEnd - aStart).coerceAtLeast(0f)
        if (len <= 0f) return 0f
        val overlap = (min(aEnd, bEnd) - max(aStart, bStart)).coerceAtLeast(0f)
        return (overlap / len).coerceIn(0f, 1f)
    }

    fun calculateIoU(a: BoundingBox, b: BoundingBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return 0f
        val areaA = a.width * a.height
        val areaB = b.width * b.height
        val union = areaA + areaB - interArea
        return if (union > 0f) (interArea / union).coerceIn(0f, 1f) else 0f
    }

    fun calculateScaleSimilarity(a: BoundingBox, b: BoundingBox): Float {
        val areaA = (a.width * a.height).coerceAtLeast(1e-6f)
        val areaB = (b.width * b.height).coerceAtLeast(1e-6f)
        return (min(areaA, areaB) / max(areaA, areaB)).coerceIn(0f, 1f)
    }

    fun centerDistance(a: BoundingBox, b: BoundingBox): Float {
        val dx = a.centerX - b.centerX
        val dy = a.centerY - b.centerY
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    fun aspectRatio(box: BoundingBox): Float {
        val w = box.width
        val h = box.height
        if (w <= 1e-5f || h <= 1e-5f) return Float.POSITIVE_INFINITY
        return max(w / h, h / w)
    }

    fun isDegenerate(box: BoundingBox): Boolean {
        val w = box.width
        val h = box.height
        return w <= 0.005f || h <= 0.005f || (w * h) <= 0.0005f || abs(w * h).isNaN()
    }
}
