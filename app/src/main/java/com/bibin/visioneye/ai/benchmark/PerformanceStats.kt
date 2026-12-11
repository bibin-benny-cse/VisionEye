package com.bibin.visioneye.ai.benchmark

import kotlin.math.ceil

/**
 * Immutable summary statistics computed from bounded monotonic duration samples.
 */
data class LatencyDistributionSnapshot(
    val sampleCount: Int = 0,
    val windowSampleCount: Int = 0,
    val minMs: Double = 0.0,
    val maxMs: Double = 0.0,
    val meanMs: Double = 0.0,
    val p50Ms: Double = 0.0,
    val p90Ms: Double = 0.0,
    val p95Ms: Double = 0.0
)

/**
 * Thread-safe bounded latency recorder keeping exact running count/min/max/mean alongside a
 * capped ring buffer of recent nanosecond samples (default 512) for percentile calculation.
 *
 * Designed for long-running mobile benchmarks where unbounded per-frame sample lists would
 * risk heap growth or GC pauses.
 */
class BoundedLatencyRecorder(
    val maxSamples: Int = DEFAULT_MAX_SAMPLES
) {
    init {
        require(maxSamples > 0) { "maxSamples must be positive" }
    }

    private val lock = Any()
    private val ringBuffer = LongArray(maxSamples)
    private var writeIndex: Int = 0
    private var retainedCount: Int = 0
    private var totalCount: Int = 0
    private var sumNs: Long = 0L
    private var minNs: Long = Long.MAX_VALUE
    private var maxNs: Long = Long.MIN_VALUE

    fun recordNs(durationNs: Long) {
        val clamped = durationNs.coerceAtLeast(0L)
        synchronized(lock) {
            totalCount++
            sumNs += clamped
            if (clamped < minNs) minNs = clamped
            if (clamped > maxNs) maxNs = clamped
            ringBuffer[writeIndex] = clamped
            writeIndex = (writeIndex + 1) % maxSamples
            if (retainedCount < maxSamples) {
                retainedCount++
            }
        }
    }

    fun recordMs(durationMs: Long) {
        recordNs(durationMs.coerceAtLeast(0L) * 1_000_000L)
    }

    fun reset() {
        synchronized(lock) {
            writeIndex = 0
            retainedCount = 0
            totalCount = 0
            sumNs = 0L
            minNs = Long.MAX_VALUE
            maxNs = Long.MIN_VALUE
        }
    }

    fun snapshot(): LatencyDistributionSnapshot = synchronized(lock) {
        if (totalCount == 0 || retainedCount == 0) {
            return@synchronized LatencyDistributionSnapshot()
        }
        val copy = LongArray(retainedCount)
        System.arraycopy(ringBuffer, 0, copy, 0, retainedCount)
        copy.sort()

        LatencyDistributionSnapshot(
            sampleCount = totalCount,
            windowSampleCount = retainedCount,
            minMs = minNs / 1_000_000.0,
            maxMs = maxNs / 1_000_000.0,
            meanMs = (sumNs.toDouble() / totalCount.toDouble()) / 1_000_000.0,
            p50Ms = nearestRankPercentile(copy, 0.50) / 1_000_000.0,
            p90Ms = nearestRankPercentile(copy, 0.90) / 1_000_000.0,
            p95Ms = nearestRankPercentile(copy, 0.95) / 1_000_000.0
        )
    }

    private fun nearestRankPercentile(sorted: LongArray, fraction: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = (ceil(fraction * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)
        return sorted[idx].toDouble()
    }

    companion object {
        const val DEFAULT_MAX_SAMPLES = 512
    }
}

/**
 * Aggregated bounded statistics across all 10 instrumented inference pipeline stages
 * and monotonic host frame-freshness intervals.
 */
class StageBenchmarkAccumulator(
    maxSamplesPerMetric: Int = BoundedLatencyRecorder.DEFAULT_MAX_SAMPLES
) {
    val conversion = BoundedLatencyRecorder(maxSamplesPerMetric)
    val rotationPreprocess = BoundedLatencyRecorder(maxSamplesPerMetric)
    val tensorPrep = BoundedLatencyRecorder(maxSamplesPerMetric)
    val pixelExtraction = BoundedLatencyRecorder(maxSamplesPerMetric)
    val rgbNormalizeAndPack = BoundedLatencyRecorder(maxSamplesPerMetric)
    val bulkBufferTransfer = BoundedLatencyRecorder(maxSamplesPerMetric)
    val outputBufferPrep = BoundedLatencyRecorder(maxSamplesPerMetric)
    val interpreter = BoundedLatencyRecorder(maxSamplesPerMetric)
    val decode = BoundedLatencyRecorder(maxSamplesPerMetric)
    val nms = BoundedLatencyRecorder(maxSamplesPerMetric)
    val detectorTotal = BoundedLatencyRecorder(maxSamplesPerMetric)
    val decisionEngine = BoundedLatencyRecorder(maxSamplesPerMetric)
    val speechSubmission = BoundedLatencyRecorder(maxSamplesPerMetric)
    val totalFrameProcessing = BoundedLatencyRecorder(maxSamplesPerMetric)

    val arrivalToAdmissionMs = BoundedLatencyRecorder(maxSamplesPerMetric)
    val analysisStartToCompletionMs = BoundedLatencyRecorder(maxSamplesPerMetric)
    val arrivalToInferenceCompletionMs = BoundedLatencyRecorder(maxSamplesPerMetric)
    val arrivalToPublicationMs = BoundedLatencyRecorder(maxSamplesPerMetric)

    fun recordStages(timings: InferenceStageTimings) {
        if (timings.conversionNs > 0L) conversion.recordNs(timings.conversionNs)
        rotationPreprocess.recordNs(timings.rotationPreprocessNs)
        tensorPrep.recordNs(timings.tensorPrepNs)
        if (timings.pixelExtractionNs > 0L || timings.rgbNormalizeAndPackNs > 0L ||
            timings.bulkBufferTransferNs > 0L || timings.outputBufferPrepNs > 0L
        ) {
            pixelExtraction.recordNs(timings.pixelExtractionNs)
            rgbNormalizeAndPack.recordNs(timings.rgbNormalizeAndPackNs)
            bulkBufferTransfer.recordNs(timings.bulkBufferTransferNs)
            outputBufferPrep.recordNs(timings.outputBufferPrepNs)
        }
        interpreter.recordNs(timings.interpreterNs)
        decode.recordNs(timings.decodeNs)
        nms.recordNs(timings.nmsNs)
        detectorTotal.recordNs(timings.detectorTotalNs)
        if (timings.decisionEngineNs > 0L || timings.totalFrameProcessingNs > 0L) {
            decisionEngine.recordNs(timings.decisionEngineNs)
            speechSubmission.recordNs(timings.speechSubmissionNs)
            totalFrameProcessing.recordNs(timings.totalFrameProcessingNs)
        }
    }

    fun recordFreshness(freshness: FrameFreshnessMetrics?) {
        if (freshness == null) return
        freshness.arrivalToAdmissionMs?.let { arrivalToAdmissionMs.recordMs(it) }
        analysisStartToCompletionMs.recordMs(freshness.analysisStartToCompletionMs)
        freshness.arrivalToInferenceCompletionMs?.let { arrivalToInferenceCompletionMs.recordMs(it) }
        freshness.arrivalToPublicationMs?.let { arrivalToPublicationMs.recordMs(it) }
    }

    fun toStageSnapshots(): StageLatencyReport = StageLatencyReport(
        conversion = conversion.snapshot(),
        rotationPreprocess = rotationPreprocess.snapshot(),
        tensorPrep = tensorPrep.snapshot(),
        pixelExtraction = pixelExtraction.snapshot(),
        rgbNormalizeAndPack = rgbNormalizeAndPack.snapshot(),
        bulkBufferTransfer = bulkBufferTransfer.snapshot(),
        outputBufferPrep = outputBufferPrep.snapshot(),
        interpreter = interpreter.snapshot(),
        decode = decode.snapshot(),
        nms = nms.snapshot(),
        detectorTotal = detectorTotal.snapshot(),
        decisionEngine = decisionEngine.snapshot(),
        speechSubmission = speechSubmission.snapshot(),
        totalFrameProcessing = totalFrameProcessing.snapshot()
    )

    fun toFreshnessSnapshots(): FreshnessLatencyReport = FreshnessLatencyReport(
        arrivalToAdmissionMs = arrivalToAdmissionMs.snapshot(),
        analysisStartToCompletionMs = analysisStartToCompletionMs.snapshot(),
        arrivalToInferenceCompletionMs = arrivalToInferenceCompletionMs.snapshot(),
        arrivalToPublicationMs = arrivalToPublicationMs.snapshot()
    )
}

data class StageLatencyReport(
    val conversion: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val rotationPreprocess: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val tensorPrep: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val pixelExtraction: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val rgbNormalizeAndPack: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val bulkBufferTransfer: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val outputBufferPrep: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val interpreter: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val decode: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val nms: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val detectorTotal: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val decisionEngine: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val speechSubmission: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val totalFrameProcessing: LatencyDistributionSnapshot = LatencyDistributionSnapshot()
)

data class FreshnessLatencyReport(
    val arrivalToAdmissionMs: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val analysisStartToCompletionMs: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val arrivalToInferenceCompletionMs: LatencyDistributionSnapshot = LatencyDistributionSnapshot(),
    val arrivalToPublicationMs: LatencyDistributionSnapshot = LatencyDistributionSnapshot()
)
