package com.bibin.visioneye.ai

import kotlin.math.ceil
import kotlin.math.max

/**
 * Per-frame buffer lifecycle counters reported by an [ObjectDetector].
 */
data class DetectorBufferStats(
    val inputBufferAllocations: Long = 0L,
    val outputBufferAllocations: Long = 0L,
    val inputBufferReuses: Long = 0L,
    val outputBufferReuses: Long = 0L,
    val reusableLetterboxBitmapAllocations: Long = 0L,
    val letterboxBitmapReuses: Long = 0L,
    val intermediateRotationBitmapAllocations: Long = 0L,
    val pixelScratchArrayAllocations: Long = 0L,
    val pixelScratchArrayReuses: Long = 0L,
    val lastBufferReallocationReason: String? = null
)

/**
 * Granular monotonic timing breakdown for a single [ObjectDetector.detectWithTelemetry] call.
 */
data class DetectorInferenceTelemetry(
    val detections: List<Detection>,
    val preprocessingMs: Double = 0.0,
    val tensorPreparationMs: Double = 0.0,
    val inferenceMs: Double = 0.0,
    val postprocessingMs: Double = 0.0,
    val inferenceSucceeded: Boolean = true,
    val bufferStats: DetectorBufferStats = DetectorBufferStats()
)

/**
 * Immutable snapshot of per-stage timings, bounded rolling statistics, and lifetime counters
 * exposed via [YoloDebugState], [CameraTestScreen], and diagnostic reports.
 */
data class PerformanceDiagnosticsSnapshot(
    val sampleCount: Int = 0,
    val windowCapacity: Int = RollingPerformanceTracker.DEFAULT_WINDOW_SIZE,

    // Latest frame stage timings (ms)
    val lastFrameConversionMs: Double = 0.0,
    val lastPreprocessingMs: Double = 0.0,
    val lastTensorPreparationMs: Double = 0.0,
    val lastInferenceMs: Double = 0.0,
    val lastPostprocessingMs: Double = 0.0,
    val lastTrackingAndSpatialMs: Double = 0.0,
    val lastRelevanceAndRankingMs: Double = 0.0,
    val lastTotalAnalysisMs: Double = 0.0,
    val lastFrameAgeMs: Long? = null,
    val lastFrameAgeSourceLabel: String = "Unavailable",

    // Bounded rolling window aggregates (ms)
    val avgAnalysisMs: Double = 0.0,
    val maxObservedAnalysisMs: Double = 0.0,
    val avgInferenceMs: Double = 0.0,
    val medianInferenceMs: Double = 0.0,
    val p95InferenceMs: Double = 0.0,
    val avgPreprocessingMs: Double = 0.0,
    val avgPostprocessingMs: Double = 0.0,
    val avgFrameAgeMs: Double = 0.0,
    val p95FrameAgeMs: Double = 0.0,
    val frameAgeSampleCount: Int = 0,

    // Observed rates (FPS)
    val cameraArrivalFps: Double = 0.0,
    val analyzedFps: Double = 0.0,
    val successfulInferenceFps: Double = 0.0,

    // Lifetime counters
    val analyzedFrameCount: Long = 0L,
    val successfulInferenceCount: Long = 0L,
    val failedInferenceCount: Long = 0L,
    val schedulerDroppedFrameCount: Long = 0L,
    val sourceConversionBitmapAllocations: Long = 0L,
    val sourceConversionBitmapReuses: Long = 0L,
    val lastSourceWidth: Int = 0,
    val lastSourceHeight: Int = 0,
    val lastFrameRotationDegrees: Int = 0,
    val bufferStats: DetectorBufferStats = DetectorBufferStats()
)

/**
 * Bounded circular-buffer performance aggregator using nearest-rank percentiles.
 *
 * Thread-safe when called from a single analysis executor or externally synchronized.
 * Percentile updates are throttled every [statsRefreshIntervalFrames] frames (and immediately
 * on first samples) to avoid sorting overhead on every frame.
 */
class RollingPerformanceTracker(
    val windowCapacity: Int = DEFAULT_WINDOW_SIZE,
    private val statsRefreshIntervalFrames: Int = DEFAULT_STATS_REFRESH_FRAMES
) {
    init {
        require(windowCapacity >= 2) { "windowCapacity must be >= 2" }
        require(statsRefreshIntervalFrames >= 1) { "statsRefreshIntervalFrames must be >= 1" }
    }

    private val lock = Any()
    private val totalAnalysisRing = DoubleArray(windowCapacity)
    private val inferenceRing = DoubleArray(windowCapacity)
    private val preprocessingRing = DoubleArray(windowCapacity)
    private val postprocessingRing = DoubleArray(windowCapacity)
    private val frameAgeRing = DoubleArray(windowCapacity)
    private val sortScratch = DoubleArray(windowCapacity)

    private var ringCursor = 0
    private var ringCount = 0
    private var ageRingCursor = 0
    private var ageRingCount = 0

    private var lifetimeAnalyzedCount = 0L
    private var lifetimeSuccessCount = 0L
    private var lifetimeFailureCount = 0L
    private var lifetimeSourceConversionAllocations = 0L
    private var lifetimeSourceConversionReuses = 0L
    private var maxObservedAnalysisMs = 0.0
    private var lastSuccessTimestampMs = 0L
    private var smoothedSuccessFps = 0.0

    private var cachedAvgAnalysisMs = 0.0
    private var cachedAvgInferenceMs = 0.0
    private var cachedMedianInferenceMs = 0.0
    private var cachedP95InferenceMs = 0.0
    private var cachedAvgPreprocessingMs = 0.0
    private var cachedAvgPostprocessingMs = 0.0
    private var cachedAvgFrameAgeMs = 0.0
    private var cachedP95FrameAgeMs = 0.0
    private var cachedSnapshot = PerformanceDiagnosticsSnapshot(windowCapacity = windowCapacity)

    fun recordFrame(
        admissionUptimeMs: Long,
        frameConversionMs: Double,
        preprocessingMs: Double,
        tensorPreparationMs: Double,
        inferenceMs: Double,
        postprocessingMs: Double,
        trackingAndSpatialMs: Double,
        relevanceAndRankingMs: Double,
        totalAnalysisMs: Double,
        frameAgeAtPublishMs: Long?,
        frameAgeSourceLabel: String,
        inferenceSucceeded: Boolean,
        cameraArrivalFps: Double,
        analyzedFps: Double,
        schedulerDroppedCount: Long,
        bufferStats: DetectorBufferStats,
        sourceWidth: Int = 0,
        sourceHeight: Int = 0,
        frameRotationDegrees: Int = 0,
        sourceConversionReused: Boolean? = null
    ): PerformanceDiagnosticsSnapshot = synchronized(lock) {
        lifetimeAnalyzedCount++
        when (sourceConversionReused) {
            true -> lifetimeSourceConversionReuses++
            false -> lifetimeSourceConversionAllocations++
            null -> Unit
        }
        if (inferenceSucceeded) {
            lifetimeSuccessCount++
            if (lastSuccessTimestampMs > 0L) {
                val dtSec = (admissionUptimeMs - lastSuccessTimestampMs) / 1000.0
                if (dtSec > 0.0) {
                    val instant = 1.0 / dtSec
                    smoothedSuccessFps = if (smoothedSuccessFps == 0.0) instant else 0.25 * instant + 0.75 * smoothedSuccessFps
                }
            }
            lastSuccessTimestampMs = admissionUptimeMs

            totalAnalysisRing[ringCursor] = totalAnalysisMs
            inferenceRing[ringCursor] = inferenceMs
            preprocessingRing[ringCursor] = preprocessingMs
            postprocessingRing[ringCursor] = postprocessingMs
            ringCursor = (ringCursor + 1) % windowCapacity
            if (ringCount < windowCapacity) ringCount++

            if (totalAnalysisMs > maxObservedAnalysisMs) {
                maxObservedAnalysisMs = totalAnalysisMs
            }

            if (frameAgeAtPublishMs != null && frameAgeAtPublishMs >= 0L) {
                frameAgeRing[ageRingCursor] = frameAgeAtPublishMs.toDouble()
                ageRingCursor = (ageRingCursor + 1) % windowCapacity
                if (ageRingCount < windowCapacity) ageRingCount++
            }
        } else {
            lifetimeFailureCount++
        }

        val shouldRefreshAggregates = ringCount <= 2 ||
            (lifetimeSuccessCount % statsRefreshIntervalFrames == 0L) ||
            !inferenceSucceeded

        if (shouldRefreshAggregates && ringCount > 0) {
            cachedAvgAnalysisMs = computeMeanLocked(totalAnalysisRing, ringCount)
            cachedAvgInferenceMs = computeMeanLocked(inferenceRing, ringCount)
            cachedMedianInferenceMs = computeNearestRankPercentileLocked(inferenceRing, ringCount, 0.50)
            cachedP95InferenceMs = computeNearestRankPercentileLocked(inferenceRing, ringCount, 0.95)
            cachedAvgPreprocessingMs = computeMeanLocked(preprocessingRing, ringCount)
            cachedAvgPostprocessingMs = computeMeanLocked(postprocessingRing, ringCount)
            if (ageRingCount > 0) {
                cachedAvgFrameAgeMs = computeMeanLocked(frameAgeRing, ageRingCount)
                cachedP95FrameAgeMs = computeNearestRankPercentileLocked(frameAgeRing, ageRingCount, 0.95)
            }
        }

        cachedSnapshot = PerformanceDiagnosticsSnapshot(
            sampleCount = ringCount,
            windowCapacity = windowCapacity,
            lastFrameConversionMs = frameConversionMs,
            lastPreprocessingMs = preprocessingMs,
            lastTensorPreparationMs = tensorPreparationMs,
            lastInferenceMs = inferenceMs,
            lastPostprocessingMs = postprocessingMs,
            lastTrackingAndSpatialMs = trackingAndSpatialMs,
            lastRelevanceAndRankingMs = relevanceAndRankingMs,
            lastTotalAnalysisMs = totalAnalysisMs,
            lastFrameAgeMs = frameAgeAtPublishMs,
            lastFrameAgeSourceLabel = frameAgeSourceLabel,
            avgAnalysisMs = cachedAvgAnalysisMs,
            maxObservedAnalysisMs = maxObservedAnalysisMs,
            avgInferenceMs = cachedAvgInferenceMs,
            medianInferenceMs = cachedMedianInferenceMs,
            p95InferenceMs = cachedP95InferenceMs,
            avgPreprocessingMs = cachedAvgPreprocessingMs,
            avgPostprocessingMs = cachedAvgPostprocessingMs,
            avgFrameAgeMs = cachedAvgFrameAgeMs,
            p95FrameAgeMs = cachedP95FrameAgeMs,
            frameAgeSampleCount = ageRingCount,
            cameraArrivalFps = cameraArrivalFps,
            analyzedFps = analyzedFps,
            successfulInferenceFps = smoothedSuccessFps,
            analyzedFrameCount = lifetimeAnalyzedCount,
            successfulInferenceCount = lifetimeSuccessCount,
            failedInferenceCount = lifetimeFailureCount,
            schedulerDroppedFrameCount = schedulerDroppedCount,
            sourceConversionBitmapAllocations = lifetimeSourceConversionAllocations,
            sourceConversionBitmapReuses = lifetimeSourceConversionReuses,
            lastSourceWidth = sourceWidth,
            lastSourceHeight = sourceHeight,
            lastFrameRotationDegrees = frameRotationDegrees,
            bufferStats = bufferStats
        )
        cachedSnapshot
    }

    fun snapshot(): PerformanceDiagnosticsSnapshot = synchronized(lock) { cachedSnapshot }

    fun reset() = synchronized(lock) {
        ringCursor = 0
        ringCount = 0
        ageRingCursor = 0
        ageRingCount = 0
        lifetimeAnalyzedCount = 0L
        lifetimeSuccessCount = 0L
        lifetimeFailureCount = 0L
        lifetimeSourceConversionAllocations = 0L
        lifetimeSourceConversionReuses = 0L
        maxObservedAnalysisMs = 0.0
        lastSuccessTimestampMs = 0L
        smoothedSuccessFps = 0.0
        cachedAvgAnalysisMs = 0.0
        cachedAvgInferenceMs = 0.0
        cachedMedianInferenceMs = 0.0
        cachedP95InferenceMs = 0.0
        cachedAvgPreprocessingMs = 0.0
        cachedAvgPostprocessingMs = 0.0
        cachedAvgFrameAgeMs = 0.0
        cachedP95FrameAgeMs = 0.0
        cachedSnapshot = PerformanceDiagnosticsSnapshot(windowCapacity = windowCapacity)
    }

    private fun computeMeanLocked(data: DoubleArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            sum += data[i]
        }
        return sum / count
    }

    private fun computeNearestRankPercentileLocked(data: DoubleArray, count: Int, percentile: Double): Double {
        if (count <= 0) return 0.0
        for (i in 0 until count) {
            sortScratch[i] = data[i]
        }
        java.util.Arrays.sort(sortScratch, 0, count)
        val rank = ceil(percentile * count).toInt().coerceIn(1, count)
        return sortScratch[rank - 1]
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE = 30
        const val DEFAULT_STATS_REFRESH_FRAMES = 5
    }
}
