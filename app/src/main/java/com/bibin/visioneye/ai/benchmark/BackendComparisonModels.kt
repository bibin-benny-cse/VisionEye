package com.bibin.visioneye.ai.benchmark

import com.bibin.visioneye.ai.BackendExecutionStatus
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorTimedResult
import com.bibin.visioneye.ai.GpuFailureCategory
import com.bibin.visioneye.ai.InferenceBackend
import com.bibin.visioneye.ai.TensorEquivalenceResult

/**
 * Raw output tensor comparison between CPU reference and experimental GPU candidate on the same frame.
 */
data class RawOutputComparisonResult(
    val cpuOutputShape: List<Int>,
    val gpuOutputShape: List<Int>,
    val shapesMatch: Boolean,
    val elementCount: Int,
    val cpuNonFiniteCount: Int,
    val gpuNonFiniteCount: Int,
    val maxAbsDiff: Float,
    val meanAbsDiff: Double,
    val rmse: Double
) {
    val isValid: Boolean
        get() = shapesMatch && cpuNonFiniteCount == 0 && gpuNonFiniteCount == 0
}

/**
 * A single class-aware bounding-box match between CPU reference and GPU candidate detections.
 */
data class MatchedDetectionPair(
    val classId: Int,
    val label: String,
    val cpuConfidence: Float,
    val gpuConfidence: Float,
    val confidenceDiff: Float,
    val iou: Float,
    val cpuBox: BoundingBox,
    val gpuBox: BoundingBox
)

/**
 * Detailed class-aware detection comparison using M1.3C-A provisional thresholds
 * (same class ID, matched-box IoU >= 0.90, abs confidence diff <= 0.05).
 */
data class BackendDetectionConsistencyResult(
    val cpuCount: Int,
    val gpuCount: Int,
    val cpuClassIds: List<Int>,
    val gpuClassIds: List<Int>,
    val matchedPairs: List<MatchedDetectionPair>,
    val unmatchedReference: List<Detection>,
    val unmatchedCandidate: List<Detection>,
    val missingHighConfidenceCentralDetections: List<Detection>,
    val classOverlapRatio: Double,
    val meanMatchedIoU: Double,
    val minMatchedIoU: Double,
    val maxConfidenceDiff: Float,
    val hasNonEmptyDetections: Boolean,
    val meetsEquivalenceCriteria: Boolean,
    val minIouThreshold: Double = 0.90,
    val maxConfidenceDiffThreshold: Float = 0.05f,
    val evidenceNote: String
)

/**
 * Single controlled benchmark leg for either CPU (4 threads) or GPU delegate.
 * Failed iterations are counted separately and never included in [stageLatencies].
 */
data class ControlledBackendLegResult(
    val legIndex: Int,
    val backend: InferenceBackend,
    val cpuThreadCount: Int,
    val warmupIterations: Int,
    val measuredIterations: Int,
    val successfulIterations: Int,
    val failedIterations: Int,
    val initializationDurationMs: Double?,
    val activationResult: String,
    val precisionConfig: String,
    val failureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
    val runtimeError: String? = null,
    val stageLatencies: StageLatencyReport = StageLatencyReport(),
    val scratchMemoryBytes: Long = 0L,
    val gpuMemoryUsageNote: String = UNAVAILABLE_GPU_MEMORY_NOTE,
    val sampleDetections: List<Detection> = emptyList()
) {
    companion object {
        const val UNAVAILABLE_GPU_MEMORY_NOTE =
            "Unavailable (TFLite 2.16.1 Java GpuDelegate API does not expose device GPU memory)"
    }
}

data class ControlledBackendComparisonSummary(
    val sourceLabel: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val repeatsPerBackend: Int,
    val executionOrder: List<InferenceBackend>,
    val legs: List<ControlledBackendLegResult>,
    val cpuInterpreterMeanMs: Double,
    val cpuDetectorMeanMs: Double,
    val gpuInterpreterMeanMs: Double?,
    val gpuDetectorMeanMs: Double?,
    val gpuFailedCount: Int,
    val startThermal: DeviceThermalSnapshot?,
    val endThermal: DeviceThermalSnapshot?,
    val consistency: BackendDetectionConsistencyResult?,
    val comparisonNote: String
)

data class SameFrameBackendVerificationResult(
    val frameSourceLabel: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val rotationDegrees: Int,
    val backendStatus: BackendExecutionStatus,
    val inputTensorEquivalence: TensorEquivalenceResult?,
    val rawOutputComparison: RawOutputComparisonResult?,
    val cpuResult: DetectorTimedResult,
    val gpuResult: DetectorTimedResult?,
    val gpuFailureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
    val gpuErrorMessage: String? = null,
    val detectionConsistency: BackendDetectionConsistencyResult?,
    val verificationNote: String
)

data class LiveBackendLegSummary(
    val legIndex: Int,
    val backend: InferenceBackend,
    val initializationDurationMs: Double?,
    val activationResult: String,
    val precisionConfig: String,
    val failureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
    val runtimeError: String? = null,
    val summary: LiveWindowBenchmarkSummary
)

data class LiveBackendComparisonSummary(
    val repeatsPerBackend: Int,
    val executionOrder: List<InferenceBackend>,
    val schedulerTargetFpsConfigured: Double,
    val legs: List<LiveBackendLegSummary>,
    val cpuDetectorMeanMs: Double,
    val cpuInterpreterMeanMs: Double,
    val cpuCompletedFps: Double,
    val gpuDetectorMeanMs: Double?,
    val gpuInterpreterMeanMs: Double?,
    val gpuCompletedFps: Double?,
    val gpuTotalFailedFrames: Long,
    val comparisonNote: String
)

data class SustainedGpuBenchmarkSummary(
    val backendStatus: BackendExecutionStatus,
    val earlyWindow: SustainedWindowSummary?,
    val lateWindow: SustainedWindowSummary?,
    val liveSummary: LiveWindowBenchmarkSummary?,
    val totalFailedInferences: Long,
    val stoppedEarlyReason: String? = null,
    val thermalProgression: String
)
