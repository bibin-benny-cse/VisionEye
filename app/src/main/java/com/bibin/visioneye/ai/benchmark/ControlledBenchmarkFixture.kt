package com.bibin.visioneye.ai.benchmark

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Generates a fixed, deterministic, non-personal 640x480 synthetic geometric Bitmap fixture
 * for controlled detector latency and cross-thread numerical stability comparison.
 *
 * NOTE: This fixture measures deterministic compute throughput and output consistency across
 * thread configurations. It does NOT represent real-world camera accuracy or recall.
 */
object ControlledBenchmarkFixture {
    const val DEFAULT_WIDTH = 640
    const val DEFAULT_HEIGHT = 480

    fun createSyntheticBitmap(
        width: Int = DEFAULT_WIDTH,
        height: Int = DEFAULT_HEIGHT
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(28, 36, 48))

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // High-contrast floor / horizon band
        paint.color = Color.rgb(64, 78, 96)
        canvas.drawRect(0f, height * 0.55f, width.toFloat(), height.toFloat(), paint)

        // Central vertical obstacle silhouette (synthetic stand-in)
        paint.color = Color.rgb(220, 180, 70)
        canvas.drawRect(width * 0.40f, height * 0.22f, width * 0.60f, height * 0.85f, paint)
        paint.color = Color.rgb(240, 210, 150)
        canvas.drawCircle(width * 0.50f, height * 0.16f, width * 0.055f, paint)

        // Left furniture-like block
        paint.color = Color.rgb(80, 175, 215)
        canvas.drawRect(width * 0.08f, height * 0.48f, width * 0.28f, height * 0.88f, paint)

        // Right tall block
        paint.color = Color.rgb(205, 95, 85)
        canvas.drawRect(width * 0.72f, height * 0.36f, width * 0.92f, height * 0.82f, paint)

        return bitmap
    }
}

/**
 * Result of comparing detector outputs between a baseline thread count and a candidate configuration.
 */
data class OutputConsistencySummary(
    val baselineCount: Int,
    val candidateCount: Int,
    val countDelta: Int,
    val sharedClassCount: Int,
    val classOverlapRatio: Double,
    val meanMatchedIoU: Double,
    val maxConfidenceDiff: Float,
    val withinTolerance: Boolean,
    val hasNonEmptyDetections: Boolean = baselineCount > 0 || candidateCount > 0,
    val baselineClassIds: List<Int> = emptyList(),
    val candidateClassIds: List<Int> = emptyList(),
    val evidenceNote: String = if (baselineCount == 0 && candidateCount == 0) {
        "ZERO_DETECTIONS: Both runs returned 0 detections; insufficient evidence of detection correctness."
    } else {
        "NON_EMPTY_DETECTIONS: $baselineCount vs $candidateCount detections compared (run consistency only, not overall model accuracy)."
    }
)

/**
 * Evaluates output stability across different interpreter thread counts or execution passes
 * using IoU/class/confidence tolerance instead of requiring exact bitwise equality.
 */
object OutputConsistencyComparator {
    fun compare(
        baseline: List<Detection>,
        candidate: List<Detection>,
        confidenceTolerance: Float = 0.02f,
        iouTolerance: Double = 0.85
    ): OutputConsistencySummary {
        if (baseline.isEmpty() && candidate.isEmpty()) {
            return OutputConsistencySummary(
                baselineCount = 0,
                candidateCount = 0,
                countDelta = 0,
                sharedClassCount = 0,
                classOverlapRatio = 1.0,
                meanMatchedIoU = 1.0,
                maxConfidenceDiff = 0f,
                withinTolerance = true,
                hasNonEmptyDetections = false,
                baselineClassIds = emptyList(),
                candidateClassIds = emptyList(),
                evidenceNote = "ZERO_DETECTIONS: Both runs returned 0 detections; insufficient evidence of detection correctness."
            )
        }

        // Compute class-ID multiset intersection
        val baseCounts = mutableMapOf<Int, Int>()
        for (d in baseline) {
            baseCounts[d.classId] = (baseCounts[d.classId] ?: 0) + 1
        }
        val remainingBase = baseCounts.toMutableMap()
        var sharedClasses = 0
        for (d in candidate) {
            val avail = remainingBase[d.classId] ?: 0
            if (avail > 0) {
                sharedClasses++
                remainingBase[d.classId] = avail - 1
            }
        }
        val maxSize = max(baseline.size, candidate.size).coerceAtLeast(1)
        val classOverlap = sharedClasses.toDouble() / maxSize.toDouble()

        // Greedy best-IoU same-class matching to measure localization & score stability
        val usedCandidate = BooleanArray(candidate.size)
        var matchedPairs = 0
        var iouSum = 0.0
        var maxConfDiff = 0f

        for (b in baseline) {
            var bestIdx = -1
            var bestIou = -1f
            for (i in candidate.indices) {
                if (usedCandidate[i] || candidate[i].classId != b.classId) continue
                val iou = computeIoU(b.boundingBox, candidate[i].boundingBox)
                if (iou > bestIou) {
                    bestIou = iou
                    bestIdx = i
                }
            }
            if (bestIdx >= 0 && bestIou >= 0f) {
                usedCandidate[bestIdx] = true
                matchedPairs++
                iouSum += bestIou.toDouble()
                val diff = abs(b.confidence - candidate[bestIdx].confidence)
                if (diff > maxConfDiff) maxConfDiff = diff
            }
        }

        val meanIoU = if (matchedPairs > 0) iouSum / matchedPairs.toDouble() else 0.0
        val countDelta = candidate.size - baseline.size
        val withinTol = abs(countDelta) <= 1 &&
            classOverlap >= 0.85 &&
            (matchedPairs == 0 || (meanIoU >= iouTolerance && maxConfDiff <= confidenceTolerance))

        return OutputConsistencySummary(
            baselineCount = baseline.size,
            candidateCount = candidate.size,
            countDelta = countDelta,
            sharedClassCount = sharedClasses,
            classOverlapRatio = classOverlap,
            meanMatchedIoU = meanIoU,
            maxConfidenceDiff = maxConfDiff,
            withinTolerance = withinTol,
            hasNonEmptyDetections = true,
            baselineClassIds = baseline.map { it.classId },
            candidateClassIds = candidate.map { it.classId },
            evidenceNote = "NON_EMPTY_DETECTIONS: ${baseline.size} vs ${candidate.size} detections compared (run consistency only, not overall model accuracy)."
        )
    }

    private fun computeIoU(a: BoundingBox, b: BoundingBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        val w = max(0f, interRight - interLeft)
        val h = max(0f, interBottom - interTop)
        val inter = w * h
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        val union = areaA + areaB - inter
        return if (union > 0f) inter / union else 0f
    }
}
