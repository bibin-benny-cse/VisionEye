package com.bibin.visioneye.ai

/**
 * Execution backend for YOLOv8 object detection inference.
 */
enum class InferenceBackend(val displayName: String) {
    /** Production reference backend (TFLite CPU / XNNPACK). */
    CPU("CPU (TFLite XNNPACK)"),

    /** Experimental developer-only TFLite GPU delegate backend. */
    GPU("GPU (Experimental TFLite Delegate)")
}

/**
 * Explicit initialization lifecycle state of the selected execution backend.
 */
enum class BackendInitializationState {
    UNINITIALIZED,
    INITIALIZING,
    READY,
    UNSUPPORTED,
    FAILED,
    RESTORING,
    CLOSED
}

/**
 * Categorized failure reason for experimental GPU acceleration or backend restoration.
 */
enum class GpuFailureCategory {
    NONE,
    DEVICE_UNSUPPORTED,
    DELEGATE_INIT_FAILED,
    INTERPRETER_INIT_FAILED,
    MODEL_SCHEMA_INVALID,
    DELEGATION_FAILED,
    INFERENCE_FAILED,
    NON_FINITE_OUTPUT,
    INVALID_OUTPUT_SHAPE,
    THREAD_AFFINITY_VIOLATION,
    RESTORATION_FAILED
}

/**
 * Precision and delegate option snapshot recorded for experimental GPU runs.
 */
data class GpuPrecisionConfig(
    val precisionLossAllowed: Boolean = false,
    val quantizedModelsAllowed: Boolean = false,
    val inferencePreferenceLabel: String = "SUSTAINED_SPEED",
    val forceBackend: String = "UNSET"
) {
    fun formatSummary(): String =
        "Float32 (precisionLossAllowed=$precisionLossAllowed, quantizedModelsAllowed=$quantizedModelsAllowed, " +
            "preference=$inferencePreferenceLabel, forceBackend=$forceBackend)"
}

/**
 * Result of querying TensorFlow Lite GPU `CompatibilityList` on the GPU owner thread.
 */
data class GpuCompatibilityResult(
    val isSupported: Boolean,
    val checkedOnThread: String,
    val precisionConfig: GpuPrecisionConfig = GpuPrecisionConfig(),
    val details: String,
    val errorMessage: String? = null
)

/**
 * Observable status distinguishing requested vs active backend, compatibility,
 * delegate activation outcome, and failure reason.
 *
 * GPU is never reported as [activeBackend] unless compatibility passed, the GPU delegate
 * and interpreter initialized on the owner thread, and model schema validation succeeded.
 */
data class BackendExecutionStatus(
    val requestedBackend: InferenceBackend = InferenceBackend.CPU,
    val activeBackend: InferenceBackend = InferenceBackend.CPU,
    val initState: BackendInitializationState = BackendInitializationState.READY,
    val cpuThreadCount: Int = 4,
    val compatibilityResult: GpuCompatibilityResult? = null,
    val precisionConfig: String = "CPU Float32 (default)",
    val delegateActivationResult: String = "CPU production default (GPU delegate not requested)",
    val failureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
    val failureReason: String? = null,
    val ownerThreadName: String? = null,
    val initializationDurationMs: Double? = null
)

/**
 * Outcome of a single backend inference pass, including failure categorization and optional
 * one-shot input/raw-output snapshots for cross-backend verification.
 */
data class BackendInferenceOutcome(
    val backend: InferenceBackend,
    val success: Boolean,
    val timedResult: DetectorTimedResult,
    val failureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
    val errorMessage: String? = null,
    val inputBufferSnapshot: java.nio.ByteBuffer? = null,
    val outputShape: List<Int> = emptyList(),
    val rawOutputValues: FloatArray? = null,
    val nonFiniteOutputCount: Int = 0
)

/**
 * Abstraction for an isolated developer experimental inference session (e.g. GPU delegate)
 * that can temporarily execute frames under [YoloFrameAnalyzer] without altering the
 * production CPU [ObjectDetector].
 */
interface ExperimentalInferenceSession {
    val backend: InferenceBackend
    fun isReady(): Boolean
    fun statusSnapshot(): BackendExecutionStatus
    fun detectWithTimings(bitmap: android.graphics.Bitmap, orientationDegrees: Int = 0): BackendInferenceOutcome
}

