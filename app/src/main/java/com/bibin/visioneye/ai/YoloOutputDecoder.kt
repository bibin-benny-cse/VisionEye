package com.bibin.visioneye.ai

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Result of validating an output tensor's dimensions and finite numerical values.
 */
data class OutputTensorValidationResult(
    val isValid: Boolean,
    val nonFiniteCount: Int = 0,
    val failureCategory: GpuFailureCategory = GpuFailureCategory.NONE,
    val failureReason: String? = null
)

/**
 * Shared asset loading, output validation, YOLO tensor decoding, and class-aware NMS
 * utilities used identically by both CPU ([YoloV8Detector]) and experimental GPU
 * ([ExperimentalGpuDetectorSession]) backends.
 */
internal object YoloOutputDecoder {

    private const val TAG = "YoloOutputDecoder"

    data class CandidateBox(
        val classId: Int,
        val confidence: Float,
        val box: BoundingBox
    )

    fun loadModelBuffer(appContext: Context, modelPath: String): Pair<ByteBuffer, Long> {
        val fileDescriptor = appContext.assets.openFd(modelPath)
        fileDescriptor.use { afd ->
            FileInputStream(afd.fileDescriptor).use { inputStream ->
                val fileChannel = inputStream.channel
                val startOffset = afd.startOffset
                val declaredLength = afd.declaredLength
                val mapped = fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
                return mapped to declaredLength
            }
        }
    }

    fun loadLabels(appContext: Context, labelPath: String): List<String> {
        val loaded = mutableListOf<String>()
        try {
            appContext.assets.open(labelPath).use { stream ->
                BufferedReader(InputStreamReader(stream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            loaded.add(trimmed)
                        }
                        line = reader.readLine()
                    }
                }
            }
            if (loaded.isNotEmpty()) {
                Log.d(TAG, "Loaded ${loaded.size} class labels from $labelPath")
                return loaded
            }
        } catch (_: Exception) {
            Log.w(TAG, "Could not load labels from $labelPath, using default COCO 80 labels.")
        }
        return YoloV8Detector.DEFAULT_COCO_LABELS
    }

    /**
     * Validates that [output] matches `[1, expectedDim1, expectedDim2]` and contains only finite floats.
     */
    fun validateOutputTensor(
        output: Array<Array<FloatArray>>,
        expectedDim1: Int,
        expectedDim2: Int
    ): OutputTensorValidationResult {
        if (output.size != 1 || output[0].size != expectedDim1) {
            return OutputTensorValidationResult(
                isValid = false,
                failureCategory = GpuFailureCategory.INVALID_OUTPUT_SHAPE,
                failureReason = "Invalid output outer dimensions: expected [1, $expectedDim1, $expectedDim2], " +
                    "got [${output.size}, ${output.firstOrNull()?.size ?: -1}, ...]"
            )
        }
        val matrix = output[0]
        var nonFinite = 0
        for (i in 0 until expectedDim1) {
            val row = matrix[i]
            if (row.size != expectedDim2) {
                return OutputTensorValidationResult(
                    isValid = false,
                    failureCategory = GpuFailureCategory.INVALID_OUTPUT_SHAPE,
                    failureReason = "Invalid output inner row[$i] length: expected $expectedDim2, got ${row.size}"
                )
            }
            for (j in 0 until expectedDim2) {
                if (!row[j].isFinite()) {
                    nonFinite++
                }
            }
        }
        if (nonFinite > 0) {
            return OutputTensorValidationResult(
                isValid = false,
                nonFiniteCount = nonFinite,
                failureCategory = GpuFailureCategory.NON_FINITE_OUTPUT,
                failureReason = "Output tensor contains $nonFinite non-finite (NaN/Infinity) values"
            )
        }
        return OutputTensorValidationResult(isValid = true)
    }

    /**
     * Flattens `[1, dim1, dim2]` output tensor into a contiguous [FloatArray] for one-shot
     * single-frame numerical comparison. Not called during live inference loops.
     */
    fun flattenOutputTensor(output: Array<Array<FloatArray>>): FloatArray {
        val matrix = output.firstOrNull() ?: return FloatArray(0)
        val dim1 = matrix.size
        val dim2 = matrix.firstOrNull()?.size ?: 0
        val flat = FloatArray(dim1 * dim2)
        var offset = 0
        for (i in 0 until dim1) {
            System.arraycopy(matrix[i], 0, flat, offset, dim2)
            offset += dim2
        }
        return flat
    }

    fun decodeYoloOutput(
        output: Array<FloatArray>,
        isChannelsFirst: Boolean,
        outputDim1: Int,
        outputDim2: Int,
        transform: LetterboxTransform,
        config: DetectorConfig
    ): List<CandidateBox> {
        val candidates = mutableListOf<CandidateBox>()

        if (isChannelsFirst) {
            val numBoxes = outputDim2
            val numClasses = outputDim1 - 4

            for (b in 0 until numBoxes) {
                var maxScore = 0f
                var maxClassId = -1

                for (c in 0 until numClasses) {
                    val score = output[4 + c][b]
                    if (score > maxScore) {
                        maxScore = score
                        maxClassId = c
                    }
                }

                if (maxScore >= config.confidenceThreshold) {
                    var cx = output[0][b]
                    var cy = output[1][b]
                    var w = output[2][b]
                    var h = output[3][b]

                    if (cx <= 1.0f && w <= 1.0f && config.inputWidth > 10) {
                        cx *= config.inputWidth
                        cy *= config.inputHeight
                        w *= config.inputWidth
                        h *= config.inputHeight
                    }

                    val normalizedBox = transform.mapBoxToNormalized(cx, cy, w, h)
                    candidates.add(CandidateBox(maxClassId, maxScore, normalizedBox))
                }
            }
        } else {
            val numBoxes = outputDim1
            val numClasses = outputDim2 - 4

            for (b in 0 until numBoxes) {
                var maxScore = 0f
                var maxClassId = -1

                for (c in 0 until numClasses) {
                    val score = output[b][4 + c]
                    if (score > maxScore) {
                        maxScore = score
                        maxClassId = c
                    }
                }

                if (maxScore >= config.confidenceThreshold) {
                    var cx = output[b][0]
                    var cy = output[b][1]
                    var w = output[b][2]
                    var h = output[b][3]

                    if (cx <= 1.0f && w <= 1.0f && config.inputWidth > 10) {
                        cx *= config.inputWidth
                        cy *= config.inputHeight
                        w *= config.inputWidth
                        h *= config.inputHeight
                    }

                    val normalizedBox = transform.mapBoxToNormalized(cx, cy, w, h)
                    candidates.add(CandidateBox(maxClassId, maxScore, normalizedBox))
                }
            }
        }

        return candidates
    }

    fun applyNms(
        candidates: List<CandidateBox>,
        labels: List<String>,
        config: DetectorConfig,
        timestampMs: Long = System.currentTimeMillis()
    ): List<Detection> {
        if (candidates.isEmpty()) return emptyList()

        val sorted = candidates.sortedByDescending { it.confidence }
        val selected = mutableListOf<CandidateBox>()

        for (candidate in sorted) {
            if (selected.size >= config.maxDetections) break

            var shouldSelect = true
            for (chosen in selected) {
                if (chosen.classId == candidate.classId) {
                    val iou = calculateIoU(chosen.box, candidate.box)
                    if (iou >= config.iouThreshold) {
                        shouldSelect = false
                        break
                    }
                }
            }

            if (shouldSelect) {
                selected.add(candidate)
            }
        }

        return selected.map { box ->
            Detection(
                classId = box.classId,
                label = labels.getOrElse(box.classId) { "class_${box.classId}" },
                confidence = box.confidence,
                boundingBox = box.box,
                position = HorizontalPosition.fromNormalizedX(
                    normalizedX = box.box.centerX,
                    leftBoundary = config.positionLeftBoundary,
                    rightBoundary = config.positionRightBoundary
                ),
                timestampMs = timestampMs
            )
        }
    }

    private fun calculateIoU(a: BoundingBox, b: BoundingBox): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)

        val interWidth = max(0f, interRight - interLeft)
        val interHeight = max(0f, interBottom - interTop)
        val interArea = interWidth * interHeight

        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        val unionArea = areaA + areaB - interArea

        return if (unionArea > 0f) interArea / unionArea else 0f
    }
}
