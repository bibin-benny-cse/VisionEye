package com.bibin.visioneye.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tensorflow.lite.Interpreter
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Concrete on-device YOLOv8n object detector using the TensorFlow Lite runtime.
 *
 * Implements:
 * - Safe asset loading with clear error states (never crashes if model is missing)
 * - YUV/Bitmap sensor rotation and letterboxing
 * - Reusable direct Float32 buffers to minimize GC allocations during 5 FPS inference
 * - Dynamic decoding supporting both [1, 84, 8400] and [1, 8400, 84] output tensors
 * - Class-aware Non-Maximum Suppression (NMS)
 * - Coordinate mapping back to normalized [0.0, 1.0] image view space
 */
class YoloV8Detector(
    private val context: Context,
    override val config: DetectorConfig = DetectorConfig()
) : ObjectDetector {

    private val appContext: Context = context.applicationContext

    private val _state = MutableStateFlow<DetectorState>(DetectorState.Uninitialized)
    override val state: StateFlow<DetectorState> = _state.asStateFlow()

    private var interpreter: Interpreter? = null
    private var _labels: List<String> = emptyList()
    override val labels: List<String>
        get() = _labels

    // Cached persistent buffers owned exclusively under interpreterLock to minimize GC churn
    private var cachedInputBuffer: ByteBuffer? = null
    private var cachedPixelArray: IntArray? = null
    private var cachedOutputArray: Array<Array<FloatArray>>? = null
    private var cachedLetterboxBitmap: Bitmap? = null
    private var cachedLetterboxCanvas: Canvas? = null
    private var cachedBoundsRect: RectF? = null
    private var cachedRotationMatrix: Matrix? = null
    private val cachedCandidates = ArrayList<CandidateBox>(128)
    private val cachedNmsSelected = ArrayList<CandidateBox>(config.maxDetections)
    private var hasValidOutputData: Boolean = false

    // Lifetime buffer lifecycle counters
    private var inputBufferAllocations: Long = 0L
    private var outputBufferAllocations: Long = 0L
    private var inputBufferReuses: Long = 0L
    private var outputBufferReuses: Long = 0L
    private var letterboxBitmapAllocations: Long = 0L
    private var letterboxBitmapReuses: Long = 0L
    private var intermediateRotationBitmapAllocations: Long = 0L
    private var pixelScratchArrayAllocations: Long = 0L
    private var pixelScratchArrayReuses: Long = 0L
    private var lastBufferReallocationReason: String? = null

    // Shape metadata determined from loaded model
    private var outputShape: IntArray = intArrayOf(1, 84, 8400)
    private var isChannelsFirst: Boolean = true // [1, 84, 8400] vs [1, 8400, 84]
    private var outputDim1: Int = 84
    private var outputDim2: Int = 8400

    private val interpreterLock = Any()

    @Volatile
    private var _recoveryAttemptCount: Int = 0
    override val recoveryAttemptCount: Int
        get() = _recoveryAttemptCount

    @Volatile
    private var _isRecoveryExhausted: Boolean = false
    override val isRecoveryExhausted: Boolean
        get() = _isRecoveryExhausted

    private var lastRecoveryAttemptMs: Long = 0L
    private var hasLoggedFirstInference: Boolean = false

    override fun initialize(): Boolean = synchronized(interpreterLock) {
        initializeLocked()
    }

    override fun retryInitialize(): Boolean = synchronized(interpreterLock) {
        if (_state.value is DetectorState.Closed) {
            return@synchronized false
        }
        _recoveryAttemptCount = 0
        _isRecoveryExhausted = false
        lastRecoveryAttemptMs = 0L
        closeInterpreterLocked()
        val ok = initializeLocked()
        if (ok) {
            lastBufferReallocationReason = "Explicit retry initialization"
        }
        ok
    }

    override fun attemptBoundedRecovery(nowMs: Long): Boolean = synchronized(interpreterLock) {
        val currentState = _state.value
        if (currentState !is DetectorState.InferenceError) {
            return@synchronized currentState is DetectorState.Ready
        }
        if (_recoveryAttemptCount >= MAX_AUTO_RECOVERY_ATTEMPTS) {
            _isRecoveryExhausted = true
            return@synchronized false
        }
        if (lastRecoveryAttemptMs > 0L && (nowMs - lastRecoveryAttemptMs) < RECOVERY_COOLDOWN_MS) {
            return@synchronized false
        }

        lastRecoveryAttemptMs = nowMs
        _recoveryAttemptCount++
        Log.w(TAG, "Attempting bounded YOLO interpreter recovery ($_recoveryAttemptCount/$MAX_AUTO_RECOVERY_ATTEMPTS)")
        closeInterpreterLocked()
        val recovered = initializeLocked()
        if (recovered) {
            lastBufferReallocationReason = "Bounded recovery #$_recoveryAttemptCount"
        } else if (_recoveryAttemptCount >= MAX_AUTO_RECOVERY_ATTEMPTS) {
            _isRecoveryExhausted = true
        }
        recovered
    }

    private fun initializeLocked(): Boolean {
        if (_state.value is DetectorState.Ready && interpreter != null) {
            return true
        }
        if (_state.value is DetectorState.Closed) {
            return false
        }

        // 1. Load labels
        _labels = loadLabels()

        // 2. Load model buffer from assets
        val modelBuffer: ByteBuffer = try {
            loadModelFile(config.modelPath)
        } catch (e: IOException) {
            val msg = "YOLOv8n model file '${config.modelPath}' not found in assets. " +
                    "Please export yolov8n.tflite and place it in app/src/main/assets/models/. " +
                    "See MODEL_SETUP.md for instructions."
            Log.w(TAG, msg)
            _state.value = DetectorState.ModelMissing(config.modelPath, "Place yolov8n.tflite in app/src/main/assets/models/")
            return false
        } catch (e: Exception) {
            val msg = "Failed to open model asset '${config.modelPath}': ${e.localizedMessage}"
            Log.e(TAG, msg, e)
            _state.value = DetectorState.ModelLoadError(msg, e)
            return false
        }

        // 3. Initialize TFLite interpreter
        return try {
            val options = Interpreter.Options().apply {
                setNumThreads(config.numThreads)
            }
            val interp = Interpreter(modelBuffer, options)

            // 4. Validate model schema before accepting for inference
            val validation = ModelValidator.validate(interp, config)
            if (!validation.isValid) {
                val failureMsg = validation.failureReason ?: "Model tensor schema is incompatible"
                val details = validation.formatSummary()
                Log.e(TAG, "Model validation failed: $failureMsg ($details)")
                interp.close()
                _state.value = DetectorState.ModelSchemaMismatch(failureMsg, details)
                return false
            }

            interpreter = interp
            Log.i(TAG, "YOLOv8 model validated successfully: ${validation.formatSummary()}")

            // Configure output shape parameters from validated tensor
            outputShape = validation.outputShapes[0]
            outputDim1 = outputShape[1]
            outputDim2 = outputShape[2]
            isChannelsFirst = outputDim1 < outputDim2 // [1, 84, 8400] vs [1, 8400, 84]

            // Pre-allocate cached input/output tensors and scratch containers once per interpreter lifecycle
            val inputBytes = config.inputByteCount
            cachedInputBuffer = ByteBuffer.allocateDirect(inputBytes).apply {
                order(ByteOrder.nativeOrder())
            }
            inputBufferAllocations++

            cachedPixelArray = IntArray(config.inputWidth * config.inputHeight)
            pixelScratchArrayAllocations++

            cachedOutputArray = Array(1) { Array(outputDim1) { FloatArray(outputDim2) } }
            outputBufferAllocations++

            val lbBitmap = Bitmap.createBitmap(config.inputWidth, config.inputHeight, Bitmap.Config.ARGB_8888)
            cachedLetterboxBitmap = lbBitmap
            cachedLetterboxCanvas = Canvas(lbBitmap)
            cachedBoundsRect = RectF()
            cachedRotationMatrix = Matrix()
            letterboxBitmapAllocations++
            hasValidOutputData = false
            lastBufferReallocationReason = "Interpreter initialized (${config.inputWidth}x${config.inputHeight})"

            hasLoggedFirstInference = false
            _state.value = DetectorState.Ready
            Log.i(TAG, "YoloV8Detector successfully initialized and ready for inference.")
            true
        } catch (e: Exception) {
            val msg = "Failed to initialize TFLite interpreter: ${e.localizedMessage}"
            Log.e(TAG, msg, e)
            _state.value = DetectorState.ModelLoadError(msg, e)
            false
        }
    }

    override fun getBufferStats(): DetectorBufferStats = synchronized(interpreterLock) {
        getBufferStatsLocked()
    }

    private fun getBufferStatsLocked(): DetectorBufferStats = DetectorBufferStats(
        inputBufferAllocations = inputBufferAllocations,
        outputBufferAllocations = outputBufferAllocations,
        inputBufferReuses = inputBufferReuses,
        outputBufferReuses = outputBufferReuses,
        reusableLetterboxBitmapAllocations = letterboxBitmapAllocations,
        letterboxBitmapReuses = letterboxBitmapReuses,
        intermediateRotationBitmapAllocations = intermediateRotationBitmapAllocations,
        pixelScratchArrayAllocations = pixelScratchArrayAllocations,
        pixelScratchArrayReuses = pixelScratchArrayReuses,
        lastBufferReallocationReason = lastBufferReallocationReason
    )

    override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
        detectWithTelemetry(bitmap, orientationDegrees).detections

    override fun detectWithTelemetry(bitmap: Bitmap, orientationDegrees: Int): DetectorInferenceTelemetry = synchronized(interpreterLock) {
        val currentInterpreter = interpreter
        if (_state.value !is DetectorState.Ready || currentInterpreter == null) {
            return@synchronized DetectorInferenceTelemetry(
                detections = emptyList(),
                inferenceSucceeded = false,
                bufferStats = getBufferStatsLocked()
            )
        }

        // Guard invalid or unsupported input frames without poisoning the interpreter
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            Log.w(TAG, "Received invalid/recycled bitmap (${bitmap.width}x${bitmap.height}). Skipping frame.")
            return@synchronized DetectorInferenceTelemetry(
                detections = emptyList(),
                inferenceSucceeded = false,
                bufferStats = getBufferStatsLocked()
            )
        }
        if (bitmap.config == Bitmap.Config.HARDWARE) {
            Log.w(TAG, "Unsupported HARDWARE bitmap passed to YoloV8Detector. Skipping frame.")
            return@synchronized DetectorInferenceTelemetry(
                detections = emptyList(),
                inferenceSucceeded = false,
                bufferStats = getBufferStatsLocked()
            )
        }

        val startTime = SystemClock.uptimeMillis()
        var letterboxedBitmap: Bitmap? = null
        var reusedBoxBitmap = false

        return@synchronized try {
            val normalizedDegrees = ((orientationDegrees % 360) + 360) % 360

            // 1. Combined single-pass rotation + uniform scaling + letterbox directly into cached destination
            val preprocStartNs = System.nanoTime()
            val persistentBoxBitmap = cachedLetterboxBitmap
            val (boxed, transform) = ImagePreprocessor.rotateAndLetterbox(
                source = bitmap,
                orientationDegrees = normalizedDegrees,
                targetWidth = config.inputWidth,
                targetHeight = config.inputHeight,
                reusableBitmap = persistentBoxBitmap,
                reusableCanvas = cachedLetterboxCanvas,
                reusableMatrix = cachedRotationMatrix,
                reusableBoundsRect = cachedBoundsRect
            )
            letterboxedBitmap = boxed
            reusedBoxBitmap = persistentBoxBitmap != null && boxed === persistentBoxBitmap
            if (reusedBoxBitmap) {
                letterboxBitmapReuses++
            } else {
                letterboxBitmapAllocations++
                lastBufferReallocationReason = "Letterbox bitmap recreated (${config.inputWidth}x${config.inputHeight})"
            }
            val preprocMs = ((System.nanoTime() - preprocStartNs).coerceAtLeast(0L)) / 1_000_000.0

            // 2. Convert to Float32 ByteBuffer in NCHW planar layout reusing pixel scratch and direct buffer
            val tensorPrepStartNs = System.nanoTime()
            val expectedInput = cachedInputBuffer
            val requiredPixels = config.inputWidth * config.inputHeight
            val expectedPixels = cachedPixelArray
            val pixelArray = if (expectedPixels != null && expectedPixels.size >= requiredPixels) {
                pixelScratchArrayReuses++
                expectedPixels
            } else {
                pixelScratchArrayAllocations++
                lastBufferReallocationReason = "Pixel scratch allocated ($requiredPixels ints)"
                IntArray(requiredPixels).also { cachedPixelArray = it }
            }
            val inputBuffer = ImagePreprocessor.bitmapToFloatBuffer(
                bitmap = boxed,
                layout = config.inputLayout,
                targetBuffer = expectedInput,
                reusablePixelArray = pixelArray
            )
            if (expectedInput != null && inputBuffer === expectedInput) {
                inputBufferReuses++
            } else {
                inputBufferAllocations++
                cachedInputBuffer = inputBuffer
                lastBufferReallocationReason = "Input buffer allocated (${config.inputByteCount}B)"
            }
            val tensorPrepMs = ((System.nanoTime() - tensorPrepStartNs).coerceAtLeast(0L)) / 1_000_000.0

            // 3. Reuse validated output tensor container owned exclusively under interpreterLock
            val persistentOutput = cachedOutputArray
            val outputArray = if (persistentOutput != null &&
                persistentOutput.size == 1 &&
                persistentOutput[0].size == outputDim1 &&
                (outputDim1 == 0 || persistentOutput[0][0].size == outputDim2)
            ) {
                outputBufferReuses++
                persistentOutput
            } else {
                outputBufferAllocations++
                lastBufferReallocationReason = "Output tensor allocated ([1, $outputDim1, $outputDim2])"
                Array(1) { Array(outputDim1) { FloatArray(outputDim2) } }.also {
                    cachedOutputArray = it
                }
            }

            // Never treat prior output contents as valid until run() + decode succeed
            hasValidOutputData = false

            // 4. Execute on-device inference
            val infStartNs = System.nanoTime()
            currentInterpreter.run(inputBuffer, outputArray)
            val infMs = ((System.nanoTime() - infStartNs).coerceAtLeast(0L)) / 1_000_000.0

            // 5. Decode output tensor + NMS
            val postStartNs = System.nanoTime()
            decodeYoloOutputIntoLocked(outputArray[0], transform, cachedCandidates)
            hasValidOutputData = true
            val nmsDetections = applyNmsLocked(cachedCandidates, config.iouThreshold, config.maxDetections)
            val postMs = ((System.nanoTime() - postStartNs).coerceAtLeast(0L)) / 1_000_000.0

            // Successful inference resets bounded recovery counters
            _recoveryAttemptCount = 0
            _isRecoveryExhausted = false

            if (!hasLoggedFirstInference) {
                hasLoggedFirstInference = true
                val elapsedMs = SystemClock.uptimeMillis() - startTime
                Log.i(TAG, "First YOLO inference succeeded in ${elapsedMs}ms (${nmsDetections.size} objects).")
            }

            DetectorInferenceTelemetry(
                detections = nmsDetections,
                preprocessingMs = preprocMs,
                tensorPreparationMs = tensorPrepMs,
                inferenceMs = infMs,
                postprocessingMs = postMs,
                inferenceSucceeded = true,
                bufferStats = getBufferStatsLocked()
            )
        } catch (t: Throwable) {
            hasValidOutputData = false
            Log.e(TAG, "Exception during YOLO detection: ${t.localizedMessage}", t)
            _state.value = DetectorState.InferenceError(t.localizedMessage ?: "Inference failed", t)
            DetectorInferenceTelemetry(
                detections = emptyList(),
                inferenceSucceeded = false,
                bufferStats = getBufferStatsLocked()
            )
        } finally {
            if (!reusedBoxBitmap && letterboxedBitmap != null && !letterboxedBitmap.isRecycled) {
                letterboxedBitmap.recycle()
            }
        }
    }

    private data class CandidateBox(
        val classId: Int,
        val confidence: Float,
        val box: BoundingBox
    )

    private fun decodeYoloOutputIntoLocked(
        output: Array<FloatArray>,
        transform: LetterboxTransform,
        candidates: ArrayList<CandidateBox>
    ) {
        candidates.clear()

        if (isChannelsFirst) {
            // Shape: [84, 8400] -> rows are [cx, cy, w, h, class0...class79]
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

                    if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) {
                        continue
                    }

                    // Some exports provide normalized [0..1] coordinates; convert to pixel if needed
                    if (cx <= 1.0f && w <= 1.0f && config.inputWidth > 10) {
                        cx *= config.inputWidth
                        cy *= config.inputHeight
                        w *= config.inputWidth
                        h *= config.inputHeight
                    }

                    val normalizedBox = transform.mapBoxToNormalized(cx, cy, w, h).sanitized() ?: continue
                    candidates.add(CandidateBox(maxClassId, maxScore, normalizedBox))
                }
            }
        } else {
            // Shape: [8400, 84] -> rows are box anchors, columns are [cx, cy, w, h, class0...class79]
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

                    if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) {
                        continue
                    }

                    if (cx <= 1.0f && w <= 1.0f && config.inputWidth > 10) {
                        cx *= config.inputWidth
                        cy *= config.inputHeight
                        w *= config.inputWidth
                        h *= config.inputHeight
                    }

                    val normalizedBox = transform.mapBoxToNormalized(cx, cy, w, h).sanitized() ?: continue
                    candidates.add(CandidateBox(maxClassId, maxScore, normalizedBox))
                }
            }
        }
    }

    private fun applyNmsLocked(
        candidates: ArrayList<CandidateBox>,
        iouThreshold: Float,
        maxDetections: Int
    ): List<Detection> {
        val selected = cachedNmsSelected
        selected.clear()
        if (candidates.isEmpty()) return emptyList()

        if (candidates.size > 1) {
            candidates.sortWith { a, b -> b.confidence.compareTo(a.confidence) }
        }

        for (candidate in candidates) {
            if (selected.size >= maxDetections) break

            var shouldSelect = true
            for (chosen in selected) {
                // Class-specific NMS
                if (chosen.classId == candidate.classId) {
                    val iou = calculateIoU(chosen.box, candidate.box)
                    if (iou >= iouThreshold) {
                        shouldSelect = false
                        break
                    }
                }
            }

            if (shouldSelect) {
                selected.add(candidate)
            }
        }

        val now = System.currentTimeMillis()
        val result = ArrayList<Detection>(selected.size)
        for (box in selected) {
            result.add(
                Detection(
                    classId = box.classId,
                    label = _labels.getOrElse(box.classId) { "class_${box.classId}" },
                    confidence = box.confidence,
                    boundingBox = box.box,
                    position = HorizontalPosition.fromNormalizedX(
                        normalizedX = box.box.centerX,
                        leftBoundary = config.positionLeftBoundary,
                        rightBoundary = config.positionRightBoundary
                    ),
                    timestampMs = now
                )
            )
        }
        return result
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

    private fun loadModelFile(path: String): ByteBuffer {
        val fileDescriptor = appContext.assets.openFd(path)
        val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
        val fileChannel = inputStream.channel
        val startOffset = fileDescriptor.startOffset
        val declaredLength = fileDescriptor.declaredLength
        return fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
    }

    private fun loadLabels(): List<String> {
        val loaded = mutableListOf<String>()
        try {
            appContext.assets.open(config.labelPath).use { stream ->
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
                Log.d(TAG, "Loaded ${loaded.size} class labels from ${config.labelPath}")
                return loaded
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not load labels from ${config.labelPath}, using default COCO 80 labels.")
        }
        return DEFAULT_COCO_LABELS
    }

    private fun closeInterpreterLocked() {
        try {
            interpreter?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing TFLite interpreter: ${e.localizedMessage}", e)
        } finally {
            interpreter = null
            cachedInputBuffer = null
            cachedPixelArray = null
            cachedOutputArray = null
            cachedLetterboxCanvas = null
            val reusableBitmap = cachedLetterboxBitmap
            cachedLetterboxBitmap = null
            if (reusableBitmap != null && !reusableBitmap.isRecycled) {
                reusableBitmap.recycle()
            }
            cachedBoundsRect = null
            cachedRotationMatrix = null
            cachedCandidates.clear()
            cachedNmsSelected.clear()
            hasValidOutputData = false
        }
    }

    override fun close() {
        synchronized(interpreterLock) {
            closeInterpreterLocked()
            _state.value = DetectorState.Closed
            Log.i(TAG, "YoloV8Detector closed and resources released.")
        }
    }

    companion object {
        private const val TAG = "YoloV8Detector"
        const val MAX_AUTO_RECOVERY_ATTEMPTS = 2
        const val RECOVERY_COOLDOWN_MS = 1500L

        val DEFAULT_COCO_LABELS = listOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
            "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
            "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
            "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
            "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
            "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
        )
    }
}
