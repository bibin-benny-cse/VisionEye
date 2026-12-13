package com.bibin.visioneye.ai

import org.tensorflow.lite.DataType

/**
 * Coordinate representation used by a YOLO detection model's bounding-box output head.
 */
enum class OutputCoordinateConvention {
    /** Automatically detects normalized [0, 1] vs input-pixel coordinates from decoded tensor range. */
    AUTO,

    /** Bounding box coordinates (cx, cy, w, h) are normalized in [0.0, 1.0] relative to input size. */
    NORMALIZED_0_1,

    /** Bounding box coordinates (cx, cy, w, h) are in model input pixel space [0.0, inputSize]. */
    INPUT_PIXELS
}

/**
 * Explicit model-variant definitions for YOLOv8n obstacle detection CPU evaluation.
 *
 * [YOLOV8N_640_FP32] remains the production default. [YOLOV8N_512_FP32] is an experimental
 * developer-only candidate evaluated against the 640 reference.
 */
enum class ObstacleModelVariant(
    val id: String,
    val displayName: String,
    val assetPath: String,
    val inputWidth: Int,
    val inputHeight: Int,
    val preferredLayout: TensorLayout,
    val acceptedLayouts: Set<TensorLayout>,
    val expectedNumFeatures: Int,
    val expectedPredictionCount: Int,
    val coordinateConvention: OutputCoordinateConvention,
    val provenanceNote: String
) {
    YOLOV8N_640_FP32(
        id = "yolov8n_640_fp32",
        displayName = "YOLOv8n 640x640 FP32 (Production)",
        assetPath = "models/yolov8n.tflite",
        inputWidth = 640,
        inputHeight = 640,
        preferredLayout = TensorLayout.NCHW,
        acceptedLayouts = setOf(TensorLayout.NCHW),
        expectedNumFeatures = 84,
        expectedPredictionCount = 8400,
        coordinateConvention = OutputCoordinateConvention.AUTO,
        provenanceNote = "Existing verified production YOLOv8n FP32 NCHW asset (12,841,243 B)"
    ),

    YOLOV8N_512_FP32(
        id = "yolov8n_512_fp32",
        displayName = "YOLOv8n 512x512 FP32 (Candidate)",
        assetPath = "models/yolov8n_512_fp32.tflite",
        inputWidth = 512,
        inputHeight = 512,
        preferredLayout = TensorLayout.NCHW,
        acceptedLayouts = setOf(TensorLayout.NCHW, TensorLayout.NHWC),
        expectedNumFeatures = 84,
        expectedPredictionCount = 5376,
        coordinateConvention = OutputCoordinateConvention.AUTO,
        provenanceNote = "Experimental 512x512 FP32 candidate exported from official Ultralytics yolov8n.pt"
    );

    fun toDetectorConfig(base: DetectorConfig = DetectorConfig()): DetectorConfig = base.copy(
        modelVariant = this,
        modelPath = assetPath,
        inputWidth = inputWidth,
        inputHeight = inputHeight,
        inputLayout = preferredLayout,
        acceptedInputLayouts = acceptedLayouts,
        expectedOutputFeatures = expectedNumFeatures,
        expectedOutputPredictions = expectedPredictionCount,
        inputDataType = DataType.FLOAT32,
        coordinateConvention = coordinateConvention
    )
}
