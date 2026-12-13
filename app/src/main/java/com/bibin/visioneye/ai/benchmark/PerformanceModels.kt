package com.bibin.visioneye.ai.benchmark

import com.bibin.visioneye.camera.frame.CameraFrameSource

/**
 * High-resolution monotonic stage timings for one frame inference and downstream processing pass.
 *
 * All stage durations are measured in monotonic nanoseconds via [System.nanoTime] so even
 * sub-millisecond postprocessing, decision-engine evaluation, and speech submission overhead
 * remain free of integer truncation.
 */
data class InferenceStageTimings(
    val conversionNs: Long = 0L,
    val rotationPreprocessNs: Long = 0L,
    val tensorPrepNs: Long = 0L,
    val pixelExtractionNs: Long = 0L,
    val rgbNormalizeAndPackNs: Long = 0L,
    val bulkBufferTransferNs: Long = 0L,
    val outputBufferPrepNs: Long = 0L,
    val interpreterNs: Long = 0L,
    val decodeNs: Long = 0L,
    val nmsNs: Long = 0L,
    val detectorTotalNs: Long = 0L,
    val decisionEngineNs: Long = 0L,
    val speechSubmissionNs: Long = 0L,
    val totalFrameProcessingNs: Long = 0L
) {
    val conversionMs: Double get() = conversionNs / 1_000_000.0
    val rotationPreprocessMs: Double get() = rotationPreprocessNs / 1_000_000.0
    val tensorPrepMs: Double get() = tensorPrepNs / 1_000_000.0
    val pixelExtractionMs: Double get() = pixelExtractionNs / 1_000_000.0
    val rgbNormalizeAndPackMs: Double get() = rgbNormalizeAndPackNs / 1_000_000.0
    val bulkBufferTransferMs: Double get() = bulkBufferTransferNs / 1_000_000.0
    val outputBufferPrepMs: Double get() = outputBufferPrepNs / 1_000_000.0
    val interpreterMs: Double get() = interpreterNs / 1_000_000.0
    val decodeMs: Double get() = decodeNs / 1_000_000.0
    val nmsMs: Double get() = nmsNs / 1_000_000.0
    val detectorTotalMs: Double get() = detectorTotalNs / 1_000_000.0
    val decisionEngineMs: Double get() = decisionEngineNs / 1_000_000.0
    val speechSubmissionMs: Double get() = speechSubmissionNs / 1_000_000.0
    val totalFrameProcessingMs: Double get() = totalFrameProcessingNs / 1_000_000.0

    companion object {
        val EMPTY = InferenceStageTimings()
    }
}

/**
 * Host-monotonic freshness and end-to-end delay measurements for a single analyzed camera frame.
 *
 * Uses host `SystemClock.elapsedRealtime` consistently for host arrival -> admission ->
 * completion -> publication intervals. Sensor timestamps ([sensorFrameAgeMs]) are reported
 * separately and never subtracted blindly against incompatible clock bases.
 */
data class FrameFreshnessMetrics(
    val frameSource: CameraFrameSource,
    val cameraWidth: Int,
    val cameraHeight: Int,
    val arrivalToAdmissionMs: Long? = null,
    val analysisStartToCompletionMs: Long = 0L,
    val arrivalToInferenceCompletionMs: Long? = null,
    val arrivalToPublicationMs: Long? = null,
    val sensorFrameAgeMs: Long? = null
)

/**
 * Actual inspected runtime metadata for the active on-device object detector.
 */
data class DetectorRuntimeMetadata(
    val modelPath: String,
    val modelAssetSizeBytes: Long? = null,
    val modelInputLayout: String,
    val modelInputShape: List<Int>,
    val modelOutputShape: List<Int>,
    val inputDataType: String,
    val outputDataType: String,
    val confidenceThreshold: Float,
    val iouThreshold: Float,
    val maxDetections: Int,
    val activeThreadCount: Int,
    val availableProcessors: Int,
    val initializationDurationMs: Double? = null,
    val runtimeExecutionNote: String,
    val tensorPackingStrategy: String = "OPTIMIZED_BULK",
    val scratchMemoryBytes: Long = 0L,
    val modelVariantId: String = "yolov8n_640_fp32",
    val coordinateConvention: String = "AUTO"
)

/**
 * Sample emitted by [com.bibin.visioneye.ai.YoloFrameAnalyzer] after processing an admitted frame.
 */
data class LiveInferenceSample(
    val completedElapsedMs: Long,
    val published: Boolean,
    val failed: Boolean,
    val stageTimings: InferenceStageTimings,
    val freshnessMetrics: FrameFreshnessMetrics? = null,
    val detectionCount: Int = 0,
    val selectedHazardCount: Int = 0,
    val errorMessage: String? = null
)
