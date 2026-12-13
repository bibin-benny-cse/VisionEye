package com.bibin.visioneye.ai.benchmark

import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorTimedResult
import com.bibin.visioneye.ai.ObstacleModelVariant

data class MatchedModelDetection(
    val classId: Int,
    val label: String,
    val referenceConfidence: Float,
    val candidateConfidence: Float,
    val confidenceDiff: Float,
    val iou: Float,
    val referenceBox: BoundingBox,
    val candidateBox: BoundingBox
)

/**
 * Class-aware normalized-coordinate detection comparison between the 640 reference model
 * and the 512 candidate model on identical input imagery.
 */
data class ModelDetectionComparisonSummary(
    val referenceCount: Int,
    val candidateCount: Int,
    val referenceClassIds: List<Int>,
    val candidateClassIds: List<Int>,
    val matchedPairs: List<MatchedModelDetection>,
    val unmatchedReference: List<Detection>,
    val additionalCandidate: List<Detection>,
    val missingHighConfidenceCentralObstacles: List<Detection>,
    val classOverlapRatio: Double,
    val meanMatchedIoU: Double,
    val minMatchedIoU: Double,
    val maxConfidenceDiff: Float,
    val hasNonEmptyDetections: Boolean,
    val agreementNote: String
)

data class ControlledModelLegResult(
    val legIndex: Int,
    val variant: ObstacleModelVariant,
    val assetPath: String,
    val modelAssetSizeBytes: Long?,
    val inputShape: List<Int>,
    val inputLayout: String,
    val outputShape: List<Int>,
    val cpuThreadCount: Int,
    val warmupIterations: Int,
    val measuredIterations: Int,
    val successfulIterations: Int,
    val failedIterations: Int,
    val initializationDurationMs: Double?,
    val stageLatencies: StageLatencyReport = StageLatencyReport(),
    val scratchMemoryBytes: Long = 0L,
    val sampleDetections: List<Detection> = emptyList(),
    val errorMessage: String? = null
)

data class ControlledModelComparisonSummary(
    val sourceLabel: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val repeatsPerVariant: Int,
    val executionOrder: List<ObstacleModelVariant>,
    val legs: List<ControlledModelLegResult>,
    val ref640InterpreterMeanMs: Double,
    val ref640DetectorMeanMs: Double,
    val cand512InterpreterMeanMs: Double?,
    val cand512DetectorMeanMs: Double?,
    val cand512FailedCount: Int,
    val startThermal: DeviceThermalSnapshot?,
    val endThermal: DeviceThermalSnapshot?,
    val detectionComparison: ModelDetectionComparisonSummary?,
    val comparisonNote: String
)

data class SameFrameModelComparisonResult(
    val frameSourceLabel: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val rotationDegrees: Int,
    val ref640Metadata: DetectorRuntimeMetadata?,
    val cand512Metadata: DetectorRuntimeMetadata?,
    val ref640Result: DetectorTimedResult,
    val cand512Result: DetectorTimedResult?,
    val cand512ErrorMessage: String? = null,
    val detectionComparison: ModelDetectionComparisonSummary?,
    val verificationNote: String
)

data class LiveModelLegSummary(
    val legIndex: Int,
    val variant: ObstacleModelVariant,
    val modelAssetSizeBytes: Long?,
    val inputLayout: String,
    val outputShape: List<Int>,
    val initializationDurationMs: Double?,
    val errorMessage: String? = null,
    val summary: LiveWindowBenchmarkSummary
)

data class LiveModelComparisonSummary(
    val repeatsPerVariant: Int,
    val executionOrder: List<ObstacleModelVariant>,
    val schedulerTargetFpsConfigured: Double,
    val legs: List<LiveModelLegSummary>,
    val ref640DetectorMeanMs: Double,
    val ref640InterpreterMeanMs: Double,
    val ref640CompletedFps: Double,
    val cand512DetectorMeanMs: Double?,
    val cand512InterpreterMeanMs: Double?,
    val cand512CompletedFps: Double?,
    val cand512FailedFrames: Long,
    val comparisonNote: String
)
