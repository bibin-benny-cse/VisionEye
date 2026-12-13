package com.bibin.visioneye.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.bibin.visioneye.ai.benchmark.DetectorRuntimeMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tensorflow.lite.Interpreter
import java.io.IOException
import java.nio.ByteBuffer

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

    // Detector-owned reusable scratch buffers (guarded by inferenceLock) to avoid per-frame allocations
    private val tensorScratchBuffers = TensorPreparationScratchBuffers()
    private var cachedOutputArray: Array<Array<FloatArray>>? = null

    // Shape metadata determined from loaded model (guarded by initLock / inferenceLock)
    @Volatile
    private var currentConfig: DetectorConfig = config
    @Volatile
    private var activeInputLayout: TensorLayout = config.inputLayout
    private var inputShape: IntArray = intArrayOf(1, config.inputChannels, config.inputHeight, config.inputWidth)
    private var outputShape: IntArray = intArrayOf(1, 84, 8400)
    private var inputDataTypeName: String = "FLOAT32"
    private var outputDataTypeName: String = "FLOAT32"
    private var modelAssetSizeBytes: Long? = null
    private var initializationDurationNs: Long? = null
    @Volatile
    private var currentThreadCount: Int = config.numThreads.coerceIn(1, 16)
    private var isChannelsFirst: Boolean = true // [1, 84, N] vs [1, N, 84]
    private var outputDim1: Int = 84
    private var outputDim2: Int = 8400

    private val initLock = Any()
    private val inferenceLock = Any()

    override fun activeThreadCount(): Int = currentThreadCount

    override fun activeConfig(): DetectorConfig = currentConfig

    override fun estimatedScratchMemoryBytes(): Long = synchronized(inferenceLock) {
        val outputBytes = cachedOutputArray?.let { out ->
            out.size.toLong() * out[0].size.toLong() * out[0][0].size.toLong() * Float.SIZE_BYTES.toLong()
        } ?: 0L
        tensorScratchBuffers.estimatedTotalScratchBytes() + outputBytes
    }

    override fun runtimeMetadata(): DetectorRuntimeMetadata {
        val threads = currentThreadCount
        val cfg = currentConfig
        return DetectorRuntimeMetadata(
            modelPath = cfg.modelPath,
            modelAssetSizeBytes = modelAssetSizeBytes,
            modelInputLayout = activeInputLayout.name,
            modelInputShape = inputShape.toList(),
            modelOutputShape = outputShape.toList(),
            inputDataType = inputDataTypeName,
            outputDataType = outputDataTypeName,
            confidenceThreshold = cfg.confidenceThreshold,
            iouThreshold = cfg.iouThreshold,
            maxDetections = cfg.maxDetections,
            activeThreadCount = threads,
            availableProcessors = Runtime.getRuntime().availableProcessors(),
            initializationDurationMs = initializationDurationNs?.let { it / 1_000_000.0 },
            runtimeExecutionNote = "TFLite CPU Interpreter (numThreads=$threads; XNNPACK runtime default; variant=${cfg.modelVariant.id})",
            tensorPackingStrategy = TensorPackingStrategy.OPTIMIZED_BULK.name,
            scratchMemoryBytes = estimatedScratchMemoryBytes(),
            modelVariantId = cfg.modelVariant.id,
            coordinateConvention = cfg.coordinateConvention.name
        )
    }

    override fun initialize(): Boolean = synchronized(initLock) {
        if (_state.value is DetectorState.Ready && interpreter != null) {
            return true
        }
        initializeWithConfigLocked(currentConfig, currentThreadCount)
    }

    override fun reconfigureThreadCount(numThreads: Int): Boolean {
        val requested = numThreads.coerceIn(1, 16)
        return synchronized(initLock) {
            synchronized(inferenceLock) {
                if (_state.value is DetectorState.Closed) {
                    return false
                }
                if (_state.value is DetectorState.Ready && interpreter != null && currentThreadCount == requested) {
                    return true
                }
                interpreter?.close()
                interpreter = null
                currentThreadCount = requested
                initializeWithConfigLocked(currentConfig, requested)
            }
        }
    }

    override fun reconfigureModel(newConfig: DetectorConfig): Boolean {
        val targetThreads = newConfig.numThreads.coerceIn(1, 16)
        return synchronized(initLock) {
            synchronized(inferenceLock) {
                if (_state.value is DetectorState.Closed) {
                    return false
                }
                if (_state.value is DetectorState.Ready &&
                    interpreter != null &&
                    currentConfig == newConfig &&
                    currentThreadCount == targetThreads
                ) {
                    return true
                }
                interpreter?.close()
                interpreter = null
                cachedOutputArray = null
                initializeWithConfigLocked(newConfig, targetThreads)
            }
        }
    }

    private fun initializeWithConfigLocked(targetConfig: DetectorConfig, numThreads: Int): Boolean {
        val initStartNs = System.nanoTime()

        // 1. Load labels
        if (_labels.isEmpty() || currentConfig.labelPath != targetConfig.labelPath) {
            _labels = YoloOutputDecoder.loadLabels(appContext, targetConfig.labelPath)
        }

        // 2. Load model buffer from assets
        val modelBuffer: ByteBuffer = try {
            val (mapped, length) = YoloOutputDecoder.loadModelBuffer(appContext, targetConfig.modelPath)
            modelAssetSizeBytes = length
            mapped
        } catch (e: IOException) {
            val msg = "YOLOv8n model file '${targetConfig.modelPath}' not found in assets."
            Log.w(TAG, msg)
            modelAssetSizeBytes = null
            _state.value = DetectorState.ModelMissing(targetConfig.modelPath, "Place model file in app/src/main/assets/models/")
            return false
        } catch (e: Exception) {
            val msg = "Failed to open model asset '${targetConfig.modelPath}': ${e.localizedMessage}"
            Log.e(TAG, msg, e)
            _state.value = DetectorState.ModelLoadError(msg, e)
            return false
        }

        // 3. Initialize TFLite interpreter
        return try {
            val options = Interpreter.Options().apply {
                setNumThreads(numThreads)
            }
            val interp = Interpreter(modelBuffer, options)

            // 4. Validate model schema before accepting for inference
            val validation = ModelValidator.validate(interp, targetConfig)
            if (!validation.isValid) {
                val failureMsg = validation.failureReason ?: "Model tensor schema is incompatible"
                val details = validation.formatSummary()
                Log.e(TAG, "Model validation failed: $failureMsg ($details)")
                interp.close()
                _state.value = DetectorState.ModelSchemaMismatch(failureMsg, details)
                return false
            }

            interpreter = interp
            currentConfig = targetConfig
            currentThreadCount = numThreads
            activeInputLayout = validation.resolvedInputLayout ?: targetConfig.inputLayout
            initializationDurationNs = (System.nanoTime() - initStartNs).coerceAtLeast(0L)
            Log.i(TAG, "YOLOv8 model '${targetConfig.modelPath}' validated ($numThreads threads, layout=$activeInputLayout): ${validation.formatSummary()}")

            // Capture actual inspected runtime input/output metadata
            if (validation.inputShapes.isNotEmpty()) {
                inputShape = validation.inputShapes[0]
            }
            if (validation.inputDataTypes.isNotEmpty()) {
                inputDataTypeName = validation.inputDataTypes[0].name
            }
            if (validation.outputShapes.isNotEmpty()) {
                outputShape = validation.outputShapes[0]
            }
            if (validation.outputDataTypes.isNotEmpty()) {
                outputDataTypeName = validation.outputDataTypes[0].name
            }
            outputDim1 = outputShape[1]
            outputDim2 = outputShape[2]
            isChannelsFirst = validation.isOutputChannelsFirst ?: (outputDim1 < outputDim2)

            // Pre-allocate detector-owned reusable input, scratch, and output buffers for targetConfig
            val pixelCount = targetConfig.inputWidth * targetConfig.inputHeight
            tensorScratchBuffers.ensurePixelArray(pixelCount)
            tensorScratchBuffers.ensureFloatArray(targetConfig.inputElementCount)
            tensorScratchBuffers.ensureDirectByteBuffer(targetConfig.inputByteCount)
            cachedOutputArray = null
            ensureOutputArrayLocked()

            _state.value = DetectorState.Ready
            Log.i(TAG, "YoloV8Detector ready (${targetConfig.modelVariant.id}, $numThreads threads, $activeInputLayout).")
            true
        } catch (e: Exception) {
            val msg = "Failed to initialize TFLite interpreter: ${e.localizedMessage}"
            Log.e(TAG, msg, e)
            _state.value = DetectorState.ModelLoadError(msg, e)
            false
        }
    }

    private fun ensureOutputArrayLocked(): Array<Array<FloatArray>> {
        val existing = cachedOutputArray
        if (existing != null &&
            existing.size == 1 &&
            existing[0].size == outputDim1 &&
            existing[0].isNotEmpty() &&
            existing[0][0].size == outputDim2
        ) {
            return existing
        }
        return Array(1) { Array(outputDim1) { FloatArray(outputDim2) } }.also {
            cachedOutputArray = it
        }
    }

    override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
        detectWithTimings(bitmap, orientationDegrees).detections

    override fun detectWithTimings(bitmap: Bitmap, orientationDegrees: Int): DetectorTimedResult =
        detectWithTensorStrategy(bitmap, orientationDegrees, TensorPackingStrategy.OPTIMIZED_BULK)

    override fun detectWithTensorStrategy(
        bitmap: Bitmap,
        orientationDegrees: Int,
        strategy: TensorPackingStrategy
    ): DetectorTimedResult = synchronized(inferenceLock) {
        val currentInterpreter = interpreter
        if (_state.value !is DetectorState.Ready || currentInterpreter == null) {
            return DetectorTimedResult(detections = emptyList())
        }

        if (bitmap.isRecycled) {
            Log.w(TAG, "Received recycled bitmap for detection. Skipping.")
            return DetectorTimedResult(detections = emptyList())
        }

        val detectorStartNs = System.nanoTime()

        return try {
            val cfg = currentConfig
            val layout = activeInputLayout
            // 1. Rotate to upright orientation & letterbox to active model dimensions
            val rotStartNs = System.nanoTime()
            val uprightBitmap = ImagePreprocessor.rotateBitmap(bitmap, orientationDegrees)
            val (letterboxedBitmap, transform) = ImagePreprocessor.letterbox(
                uprightBitmap = uprightBitmap,
                targetWidth = cfg.inputWidth,
                targetHeight = cfg.inputHeight
            )
            val rotationPreprocessNs = (System.nanoTime() - rotStartNs).coerceAtLeast(0L)

            // 2. Convert to Float32 ByteBuffer & prepare reusable output tensor buffer
            tensorScratchBuffers.resetLastTimings()
            val tensorPrepStartNs = System.nanoTime()
            val inputBuffer = ImagePreprocessor.bitmapToFloatBuffer(
                bitmap = letterboxedBitmap,
                layout = layout,
                strategy = strategy,
                scratchBuffers = tensorScratchBuffers
            )
            val outputPrepStartNs = System.nanoTime()
            val outputArray = ensureOutputArrayLocked()
            val outputPrepEndNs = System.nanoTime()
            val outputBufferPrepNs = (outputPrepEndNs - outputPrepStartNs).coerceAtLeast(0L)
            val tensorPrepNs = (outputPrepEndNs - tensorPrepStartNs).coerceAtLeast(0L)

            // 3. Execute on-device TFLite interpreter
            val interpStartNs = System.nanoTime()
            currentInterpreter.run(inputBuffer, outputArray)
            val interpreterNs = (System.nanoTime() - interpStartNs).coerceAtLeast(0L)

            // 4. Decode output tensor into candidate detections
            val decodeStartNs = System.nanoTime()
            val candidates = YoloOutputDecoder.decodeYoloOutput(
                output = outputArray[0],
                isChannelsFirst = isChannelsFirst,
                outputDim1 = outputDim1,
                outputDim2 = outputDim2,
                transform = transform,
                config = cfg
            )
            val decodeNs = (System.nanoTime() - decodeStartNs).coerceAtLeast(0L)

            // 5. Non-Maximum Suppression (NMS)
            val nmsStartNs = System.nanoTime()
            val nmsDetections = YoloOutputDecoder.applyNms(candidates, _labels, cfg)
            val nmsNs = (System.nanoTime() - nmsStartNs).coerceAtLeast(0L)

            val detectorTotalNs = (System.nanoTime() - detectorStartNs).coerceAtLeast(0L)
            DetectorTimedResult(
                detections = nmsDetections,
                rotationPreprocessNs = rotationPreprocessNs,
                tensorPrepNs = tensorPrepNs,
                pixelExtractionNs = tensorScratchBuffers.lastPixelExtractionNs,
                rgbNormalizeAndPackNs = tensorScratchBuffers.lastRgbNormalizeAndPackNs,
                bulkBufferTransferNs = tensorScratchBuffers.lastBulkBufferTransferNs,
                outputBufferPrepNs = outputBufferPrepNs,
                interpreterNs = interpreterNs,
                decodeNs = decodeNs,
                nmsNs = nmsNs,
                detectorTotalNs = detectorTotalNs
            )
        } catch (e: Exception) {
            Log.e(TAG, "Exception during YOLO detection: ${e.localizedMessage}", e)
            _state.value = DetectorState.InferenceError(e.localizedMessage ?: "Inference failed", e)
            val totalNs = (System.nanoTime() - detectorStartNs).coerceAtLeast(0L)
            DetectorTimedResult(detections = emptyList(), detectorTotalNs = totalNs)
        }
    }

    override fun compareTensorPreparationStrategies(
        bitmap: Bitmap,
        orientationDegrees: Int
    ): TensorEquivalenceResult? = synchronized(inferenceLock) {
        if (bitmap.isRecycled) return null
        val cfg = currentConfig
        val layout = activeInputLayout
        val uprightBitmap = ImagePreprocessor.rotateBitmap(bitmap, orientationDegrees)
        val (letterboxedBitmap, _) = ImagePreprocessor.letterbox(
            uprightBitmap = uprightBitmap,
            targetWidth = cfg.inputWidth,
            targetHeight = cfg.inputHeight
        )
        val refBuffer = ImagePreprocessor.bitmapToFloatBuffer(
            bitmap = letterboxedBitmap,
            layout = layout,
            strategy = TensorPackingStrategy.REFERENCE_SCALAR
        )
        val optBuffer = ImagePreprocessor.bitmapToFloatBuffer(
            bitmap = letterboxedBitmap,
            layout = layout,
            strategy = TensorPackingStrategy.OPTIMIZED_BULK,
            scratchBuffers = tensorScratchBuffers
        )
        ImagePreprocessor.compareTensorBuffers(refBuffer, optBuffer)
    }

    override fun recoverFromTransientError() {
        synchronized(inferenceLock) {
            if (interpreter != null && _state.value is DetectorState.InferenceError) {
                _state.value = DetectorState.Ready
                Log.i(TAG, "Recovered YoloV8Detector from transient InferenceError back to Ready.")
            }
        }
    }

    override fun close() {
        synchronized(initLock) {
            synchronized(inferenceLock) {
                try {
                    interpreter?.close()
                    interpreter = null
                    tensorScratchBuffers.clear()
                    cachedOutputArray = null
                    _state.value = DetectorState.Closed
                    Log.i(TAG, "YoloV8Detector closed and resources released.")
                } catch (e: Exception) {
                    Log.e(TAG, "Error closing TFLite interpreter: ${e.localizedMessage}", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "YoloV8Detector"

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
