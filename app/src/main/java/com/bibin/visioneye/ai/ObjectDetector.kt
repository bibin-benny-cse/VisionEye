package com.bibin.visioneye.ai

import android.graphics.Bitmap
import com.bibin.visioneye.ai.benchmark.DetectorRuntimeMetadata
import kotlinx.coroutines.flow.StateFlow

/**
 * Diagnostic status code for YOLO object detection.
 */
enum class DetectorStatusCode {
    MODEL_READY,
    MODEL_MISSING,
    MODEL_LOAD_ERROR,
    MODEL_SCHEMA_MISMATCH,
    INFERENCE_ERROR,
    INITIALIZING,
    CLOSED
}

/**
 * Lifecycle and health state of the object detection engine.
 *
 * Clearly distinguishes missing model files, load failures, schema mismatches,
 * and inference errors while providing clean user-facing status text and detailed
 * diagnostic information for development.
 */
sealed interface DetectorState {
    val statusCode: DetectorStatusCode
    val userStatusMessage: String
    val diagnosticDetails: String?

    data object Uninitialized : DetectorState {
        override val statusCode = DetectorStatusCode.INITIALIZING
        override val userStatusMessage = "INITIALIZING"
        override val diagnosticDetails = null
    }

    data object Ready : DetectorState {
        override val statusCode = DetectorStatusCode.MODEL_READY
        override val userStatusMessage = "READY"
        override val diagnosticDetails = null
    }

    data class ModelMissing(
        val modelPath: String,
        val details: String = "Place yolov8n.tflite in app/src/main/assets/models/"
    ) : DetectorState {
        override val statusCode = DetectorStatusCode.MODEL_MISSING
        override val userStatusMessage = "MODEL MISSING"
        override val diagnosticDetails = "Asset '$modelPath' not found. $details"
    }

    data class ModelLoadError(
        val message: String,
        val cause: Throwable? = null
    ) : DetectorState {
        override val statusCode = DetectorStatusCode.MODEL_LOAD_ERROR
        override val userStatusMessage = "MODEL LOAD ERROR"
        override val diagnosticDetails = cause?.localizedMessage ?: message
    }

    data class ModelSchemaMismatch(
        val reason: String,
        val details: String
    ) : DetectorState {
        override val statusCode = DetectorStatusCode.MODEL_SCHEMA_MISMATCH
        override val userStatusMessage = "MODEL SCHEMA MISMATCH"
        override val diagnosticDetails = "$reason. $details"
    }

    data class InferenceError(
        val message: String,
        val cause: Throwable? = null
    ) : DetectorState {
        override val statusCode = DetectorStatusCode.INFERENCE_ERROR
        override val userStatusMessage = "INFERENCE ERROR"
        override val diagnosticDetails = cause?.localizedMessage ?: message
    }

    data object Closed : DetectorState {
        override val statusCode = DetectorStatusCode.CLOSED
        override val userStatusMessage = "CLOSED"
        override val diagnosticDetails = null
    }

    // Backward-compatibility variants
    data class ModelNotFound(val modelPath: String, val message: String) : DetectorState {
        override val statusCode = DetectorStatusCode.MODEL_MISSING
        override val userStatusMessage = "MODEL MISSING"
        override val diagnosticDetails = "Asset '$modelPath' not found. $message"
    }

    data class Error(val message: String, val cause: Throwable? = null) : DetectorState {
        override val statusCode = DetectorStatusCode.MODEL_LOAD_ERROR
        override val userStatusMessage = "MODEL LOAD ERROR"
        override val diagnosticDetails = cause?.localizedMessage ?: message
    }
}

/**
 * Output from a single object-detection execution pass along with stage-level monotonic timings.
 */
data class DetectorTimedResult(
    val detections: List<Detection>,
    val rotationPreprocessNs: Long = 0L,
    val tensorPrepNs: Long = 0L,
    val pixelExtractionNs: Long = 0L,
    val rgbNormalizeAndPackNs: Long = 0L,
    val bulkBufferTransferNs: Long = 0L,
    val outputBufferPrepNs: Long = 0L,
    val interpreterNs: Long = 0L,
    val decodeNs: Long = 0L,
    val nmsNs: Long = 0L,
    val detectorTotalNs: Long = 0L
)

/**
 * Architectural contract for on-device object detection in VisionEye.
 *
 * Exposing object detection behind this interface decouples inference models from the
 * camera pipeline and sensor fusion layers, allowing models (e.g. YOLOv8, YOLOv10,
 * quantized TFLite vs FP16) to be swapped without modifying camera or UI components.
 */
interface ObjectDetector : AutoCloseable {
    /**
     * Observable stream of current detector status.
     */
    val state: StateFlow<DetectorState>

    /**
     * Active detector configuration and thresholds.
     */
    val config: DetectorConfig

    /**
     * List of class labels recognized by the loaded model.
     */
    val labels: List<String>

    /**
     * Initializes the underlying runtime and loads the model asset.
     *
     * @return True if model loaded successfully and state is [DetectorState.Ready],
     *         false if model asset is missing or initialization failed.
     */
    fun initialize(): Boolean

    /**
     * Executes object detection on the provided [bitmap] taking into account
     * the camera sensor's [orientationDegrees].
     *
     * Preprocessing, model inference, and NMS post-processing must execute on
     * the calling thread (which must be a background worker thread).
     *
     * @param bitmap Raw image bitmap from the camera frame.
     * @param orientationDegrees Sensor orientation (e.g. 90, 270) to align the image upright.
     * @return List of detected objects with normalized bounding boxes and confidence scores.
     */
    fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection>

    /**
     * Executes object detection and returns stage-level monotonic nanosecond timings.
     */
    fun detectWithTimings(bitmap: Bitmap, orientationDegrees: Int = 0): DetectorTimedResult {
        val startNs = System.nanoTime()
        val dets = detect(bitmap, orientationDegrees)
        val totalNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
        return DetectorTimedResult(detections = dets, detectorTotalNs = totalNs)
    }

    /**
     * Executes object detection using an explicit [TensorPackingStrategy] for developer A/B
     * benchmarking and equivalence checks.
     */
    fun detectWithTensorStrategy(
        bitmap: Bitmap,
        orientationDegrees: Int = 0,
        strategy: TensorPackingStrategy = TensorPackingStrategy.OPTIMIZED_BULK
    ): DetectorTimedResult = detectWithTimings(bitmap, orientationDegrees)

    /**
     * Compares raw Float32 input tensors produced by [TensorPackingStrategy.REFERENCE_SCALAR]
     * and [TensorPackingStrategy.OPTIMIZED_BULK] on the exact same preprocessed frame.
     */
    fun compareTensorPreparationStrategies(
        bitmap: Bitmap,
        orientationDegrees: Int = 0
    ): TensorEquivalenceResult? = null

    /**
     * Runs one-shot inference and captures input/raw-output tensor snapshots for developer
     * cross-backend correctness verification. Never intended for continuous live frame loops.
     */
    fun detectForVerification(
        bitmap: Bitmap,
        orientationDegrees: Int = 0
    ): BackendInferenceOutcome {
        val timed = detectWithTimings(bitmap, orientationDegrees)
        val failed = state.value is DetectorState.InferenceError || state.value !is DetectorState.Ready
        return BackendInferenceOutcome(
            backend = InferenceBackend.CPU,
            success = !failed,
            timedResult = timed,
            failureCategory = if (failed) GpuFailureCategory.INFERENCE_FAILED else GpuFailureCategory.NONE,
            errorMessage = if (failed) state.value.diagnosticDetails ?: state.value.userStatusMessage else null
        )
    }

    /**
     * Returns the current capacity (in bytes) of detector-owned reusable scratch buffers.
     */
    fun estimatedScratchMemoryBytes(): Long = 0L

    /**
     * Returns actual inspected runtime metadata for benchmarking and diagnostics.
     */
    fun runtimeMetadata(): DetectorRuntimeMetadata = DetectorRuntimeMetadata(
        modelPath = config.modelPath,
        modelAssetSizeBytes = null,
        modelInputLayout = config.inputLayout.name,
        modelInputShape = listOf(1, config.inputChannels, config.inputHeight, config.inputWidth),
        modelOutputShape = emptyList(),
        inputDataType = "FLOAT32",
        outputDataType = "FLOAT32",
        confidenceThreshold = config.confidenceThreshold,
        iouThreshold = config.iouThreshold,
        maxDetections = config.maxDetections,
        activeThreadCount = activeThreadCount(),
        availableProcessors = Runtime.getRuntime().availableProcessors(),
        initializationDurationMs = null,
        runtimeExecutionNote = "ObjectDetector runtime (${config.numThreads} threads configured)"
    )

    /**
     * Returns the currently active CPU thread count used by the detector interpreter.
     */
    fun activeThreadCount(): Int = config.numThreads

    /**
     * Reconfigures interpreter CPU thread count for controlled developer benchmarking.
     * Always restore production thread count after benchmark completion.
     */
    fun reconfigureThreadCount(numThreads: Int): Boolean = false

    /**
     * Resets a transient [DetectorState.InferenceError] back to [DetectorState.Ready]
     * when the caller switches camera sources or restarts a fresh perception session,
     * provided the underlying interpreter remains valid.
     */
    fun recoverFromTransientError() {}

    /**
     * Releases native interpreter memory and execution delegates.
     */
    override fun close()
}
