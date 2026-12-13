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
    val failureReason: String? = null
)

/**
 * Shared asset loading, output validation, YOLO tensor decoding, and class-aware NMS
 * utilities used across YOLOv8n CPU model variants ([ObstacleModelVariant]).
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
                failureReason = "Output tensor contains $nonFinite non-finite (NaN/Infinity) values"
            )
        }
        return OutputTensorValidationResult(isValid = true)
    }

    /**
     * Determines whether YOLO box coordinates `(cx, cy, w, h)` in [output] are normalized `[0, 1]`
     * or already in model input pixel space `[0, inputSize]`.
     */
    internal fun shouldScaleNormalizedCoordinates(
        output: Array<FloatArray>,
        isChannelsFirst: Boolean,
        numBoxes: Int,
        config: DetectorConfig
    ): Boolean {
        if (config.inputWidth <= 10 || config.inputHeight <= 10) return false
        return when (config.coordinateConvention) {
            OutputCoordinateConvention.NORMALIZED_0_1 -> true
            OutputCoordinateConvention.INPUT_PIXELS -> false
            OutputCoordinateConvention.AUTO -> {
                var maxAbsCoord = 0f
                if (isChannelsFirst) {
                    for (b in 0 until numBoxes) {
                        val cx = output[0][b]
                        val cy = output[1][b]
                        val w = output[2][b]
                        val h = output[3][b]
                        if (cx.isFinite() && cy.isFinite() && w.isFinite() && h.isFinite()) {
                            val localMax = max(max(cx, cy), max(w, h))
                            if (localMax > maxAbsCoord) maxAbsCoord = localMax
                            if (maxAbsCoord > 1.5f) return false
                        }
                    }
                } else {
                    for (b in 0 until numBoxes) {
                        val row = output[b]
                        val cx = row[0]
                        val cy = row[1]
                        val w = row[2]
                        val h = row[3]
                        if (cx.isFinite() && cy.isFinite() && w.isFinite() && h.isFinite()) {
                            val localMax = max(max(cx, cy), max(w, h))
                            if (localMax > maxAbsCoord) maxAbsCoord = localMax
                            if (maxAbsCoord > 1.5f) return false
                        }
                    }
                }
                true
            }
        }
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
        val numBoxes = if (isChannelsFirst) outputDim2 else outputDim1
        val numClasses = (if (isChannelsFirst) outputDim1 else outputDim2) - 4
        if (numBoxes <= 0 || numClasses <= 0) return candidates

        val scaleNormalized = shouldScaleNormalizedCoordinates(output, isChannelsFirst, numBoxes, config)

        if (isChannelsFirst) {
            for (b in 0 until numBoxes) {
                var maxScore = 0f
                var maxClassId = -1

                for (c in 0 until numClasses) {
                    val score = output[4 + c][b]
                    if (score.isFinite() && score > maxScore) {
                        maxScore = score
                        maxClassId = c
                    }
                }

                if (maxClassId >= 0 && maxScore >= config.confidenceThreshold) {
                    var cx = output[0][b]
                    var cy = output[1][b]
                    var w = output[2][b]
                    var h = output[3][b]
                    if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite()) continue

                    if (scaleNormalized) {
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
            for (b in 0 until numBoxes) {
                val row = output[b]
                var maxScore = 0f
                var maxClassId = -1

                for (c in 0 until numClasses) {
                    val score = row[4 + c]
                    if (score.isFinite() && score > maxScore) {
                        maxScore = score
                        maxClassId = c
                    }
                }

                if (maxClassId >= 0 && maxScore >= config.confidenceThreshold) {
                    var cx = row[0]
                    var cy = row[1]
                    var w = row[2]
                    var h = row[3]
                    if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite()) continue

                    if (scaleNormalized) {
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
