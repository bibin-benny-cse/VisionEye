package com.bibin.visioneye.path

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import com.bibin.visioneye.ai.DetectorState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

/**
 * Interface decoupling on-device semantic segmentation from [PathFrameAnalyzer].
 */
interface PathSurfaceSegmenter : AutoCloseable {
    val state: StateFlow<DetectorState>
    val config: PathConfig

    fun initialize(): Boolean
    fun retryInitialize(): Boolean = initialize()
    fun segment(bitmap: Bitmap, orientationDegrees: Int): PathSegmentationOutput?
    override fun close()
}

/**
 * TFLite-backed semantic segmenter supporting DeepLabV3 MobileNetV2 (ADE20K indoor floor +
 * outdoor sidewalk/road) and the BiSeNetV2 Cityscapes fallback model.
 *
 * Performs upright camera rotation + direct bilinear resize, RGB normalization
 * `(pixel / 127.5f) - 1.0f`, and dynamic tensor schema validation without fabricating output.
 */
class BiSeNetV2PathSegmenter(
    private val context: Context,
    override val config: PathConfig = PathConfig()
) : PathSurfaceSegmenter {

    private enum class InputLayout { NHWC, NCHW }
    private enum class OutputKind { NHWC_LOGITS, NCHW_LOGITS, CLASS_MAP }

    private val appContext: Context = context.applicationContext
    private val lock = Any()

    private val _state = MutableStateFlow<DetectorState>(DetectorState.Uninitialized)
    override val state: StateFlow<DetectorState> = _state.asStateFlow()

    private var interpreter: Interpreter? = null
    private var labels: List<String> = DEFAULT_CITYSCAPES_LABELS

    // Validated tensor contract discovered from loaded TFLite model
    private var inputWidth = 513
    private var inputHeight = 513
    private var inputLayout = InputLayout.NHWC
    private var inputDataType = DataType.FLOAT32

    private var outputHeight = 513
    private var outputWidth = 513
    private var outputChannels = 151
    private var outputKind = OutputKind.NHWC_LOGITS
    private var outputDataType = DataType.FLOAT32

    // Interpreter-scoped reusable buffers
    private var cachedInputBitmap: Bitmap? = null
    private var cachedInputCanvas: Canvas? = null
    private var cachedResizePaint: Paint? = null
    private var cachedRotationMatrix: Matrix? = null
    private var cachedBoundsRect: RectF? = null
    private var cachedPixelArray: IntArray? = null
    private var cachedInputBuffer: ByteBuffer? = null
    private var cachedOutputBuffer: ByteBuffer? = null
    private var cachedNormLutR: FloatArray = buildNormalizationLut(config.channelMeanR, config.channelStdR)
    private var cachedNormLutG: FloatArray = buildNormalizationLut(config.channelMeanG, config.channelStdG)
    private var cachedNormLutB: FloatArray = buildNormalizationLut(config.channelMeanB, config.channelStdB)

    override fun initialize(): Boolean = synchronized(lock) {
        initializeLocked()
    }

    override fun retryInitialize(): Boolean = synchronized(lock) {
        if (_state.value is DetectorState.Closed) return@synchronized false
        closeInterpreterLocked()
        initializeLocked()
    }

    private fun initializeLocked(): Boolean {
        if (_state.value is DetectorState.Ready && interpreter != null) return true
        if (_state.value is DetectorState.Closed) return false

        labels = loadLabelsLocked()

        val modelBuffer = try {
            loadModelFile(config.modelPath)
        } catch (e: IOException) {
            _state.value = DetectorState.ModelMissing(
                modelPath = config.modelPath,
                details = "Place ${config.modelPath} in app/src/main/assets/ (see PATH_MODEL_SETUP.md)."
            )
            return false
        } catch (e: Exception) {
            _state.value = DetectorState.ModelLoadError(
                message = "Failed to open path segmentation model '${config.modelPath}'",
                cause = e
            )
            return false
        }

        return try {
            val options = Interpreter.Options().apply {
                setNumThreads(config.numThreads)
            }
            val interp = Interpreter(modelBuffer, options)
            if (!validateAndConfigureLocked(interp)) {
                interp.close()
                return false
            }

            interpreter = interp
            allocateBuffersLocked(interp)
            _state.value = DetectorState.Ready
            Log.i(
                TAG,
                "BiSeNetV2PathSegmenter ready: in=${inputWidth}x${inputHeight}($inputLayout,$inputDataType) " +
                    "out=${outputWidth}x${outputHeight}x$outputChannels($outputKind,$outputDataType)"
            )
            true
        } catch (e: Exception) {
            _state.value = DetectorState.ModelLoadError(
                message = "Failed to initialize path segmentation interpreter: ${e.localizedMessage}",
                cause = e
            )
            false
        }
    }

    private fun validateAndConfigureLocked(interp: Interpreter): Boolean {
        if (interp.inputTensorCount != 1 || interp.outputTensorCount != 1) {
            _state.value = DetectorState.ModelSchemaMismatch(
                reason = "Expected 1 input and 1 output tensor",
                details = "Found inputs=${interp.inputTensorCount}, outputs=${interp.outputTensorCount}"
            )
            return false
        }

        val inTensor = interp.getInputTensor(0)
        val inShape = inTensor.shape()
        val inType = inTensor.dataType()
        if (inShape.size != 4 || inShape[0] != 1 || (inType != DataType.FLOAT32 && inType != DataType.UINT8)) {
            _state.value = DetectorState.ModelSchemaMismatch(
                reason = "Unsupported path input tensor",
                details = "shape=${inShape.contentToString()} dtype=$inType"
            )
            return false
        }

        if (inShape[3] == 3) {
            inputLayout = InputLayout.NHWC
            inputHeight = inShape[1]
            inputWidth = inShape[2]
        } else if (inShape[1] == 3) {
            inputLayout = InputLayout.NCHW
            inputHeight = inShape[2]
            inputWidth = inShape[3]
        } else {
            _state.value = DetectorState.ModelSchemaMismatch(
                reason = "Input tensor does not have 3 RGB channels",
                details = "shape=${inShape.contentToString()}"
            )
            return false
        }

        if (inputWidth < 64 || inputHeight < 64) {
            _state.value = DetectorState.ModelSchemaMismatch(
                reason = "Input spatial resolution too small",
                details = "${inputWidth}x${inputHeight}"
            )
            return false
        }
        inputDataType = inType

        val outTensor = interp.getOutputTensor(0)
        val outShape = outTensor.shape()
        val outType = outTensor.dataType()
        val outValid = when (outShape.size) {
            2 -> {
                if (!isSupportedClassMapType(outType)) {
                    false
                } else {
                    outputKind = OutputKind.CLASS_MAP
                    outputHeight = outShape[0]
                    outputWidth = outShape[1]
                    outputChannels = 1
                    true
                }
            }
            3 -> {
                if (outShape[0] != 1 || !isSupportedClassMapType(outType)) {
                    false
                } else {
                    outputKind = OutputKind.CLASS_MAP
                    outputHeight = outShape[1]
                    outputWidth = outShape[2]
                    outputChannels = 1
                    true
                }
            }
            4 -> {
                when {
                    outShape[0] != 1 -> false
                    outShape[3] == 1 && isSupportedClassMapType(outType) -> {
                        outputKind = OutputKind.CLASS_MAP
                        outputHeight = outShape[1]
                        outputWidth = outShape[2]
                        outputChannels = 1
                        true
                    }
                    outShape[3] >= 2 && (outShape[1] >= 16 && outShape[2] >= 16) && outType == DataType.FLOAT32 -> {
                        outputKind = OutputKind.NHWC_LOGITS
                        outputHeight = outShape[1]
                        outputWidth = outShape[2]
                        outputChannels = outShape[3]
                        true
                    }
                    outShape[1] >= 2 && (outShape[2] >= 16 && outShape[3] >= 16) && outType == DataType.FLOAT32 -> {
                        outputKind = OutputKind.NCHW_LOGITS
                        outputChannels = outShape[1]
                        outputHeight = outShape[2]
                        outputWidth = outShape[3]
                        true
                    }
                    else -> false
                }
            }
            else -> false
        }

        if (!outValid || outputHeight <= 0 || outputWidth <= 0) {
            _state.value = DetectorState.ModelSchemaMismatch(
                reason = "Unsupported path segmentation output tensor",
                details = "shape=${outShape.contentToString()} dtype=$outType"
            )
            return false
        }
        outputDataType = outType

        val requiredMaxClass = maxOf(config.roadClassId, config.sidewalkClassId, config.floorClassId)
        if (outputKind != OutputKind.CLASS_MAP && requiredMaxClass >= outputChannels) {
            _state.value = DetectorState.ModelSchemaMismatch(
                reason = "Output channels insufficient for configured floor/sidewalk/road indices",
                details = "channels=$outputChannels required>$requiredMaxClass"
            )
            return false
        }
        return true
    }

    private fun isSupportedClassMapType(dataType: DataType): Boolean =
        dataType == DataType.INT32 || dataType == DataType.INT64 || dataType == DataType.UINT8

    private fun allocateBuffersLocked(interp: Interpreter) {
        val resizedBmp = Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
        cachedInputBitmap = resizedBmp
        cachedInputCanvas = Canvas(resizedBmp)
        cachedResizePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            isFilterBitmap = true
            isDither = false
        }
        cachedRotationMatrix = Matrix()
        cachedBoundsRect = RectF()
        cachedPixelArray = IntArray(inputWidth * inputHeight)
        cachedNormLutR = buildNormalizationLut(config.channelMeanR, config.channelStdR)
        cachedNormLutG = buildNormalizationLut(config.channelMeanG, config.channelStdG)
        cachedNormLutB = buildNormalizationLut(config.channelMeanB, config.channelStdB)

        val inBytes = interp.getInputTensor(0).numBytes()
        cachedInputBuffer = ByteBuffer.allocateDirect(inBytes).order(ByteOrder.nativeOrder())

        val outBytes = interp.getOutputTensor(0).numBytes()
        cachedOutputBuffer = ByteBuffer.allocateDirect(outBytes).order(ByteOrder.nativeOrder())
    }

    override fun segment(bitmap: Bitmap, orientationDegrees: Int): PathSegmentationOutput? = synchronized(lock) {
        val interp = interpreter
        if (_state.value !is DetectorState.Ready || interp == null) return@synchronized null
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@synchronized null

        val startMs = SystemClock.uptimeMillis()
        var fallbackBitmap: Bitmap? = null

        return@synchronized try {
            val persistentResized = cachedInputBitmap
            val resizedBitmap = rotateAndResizeDirectLocked(bitmap, orientationDegrees)
            if (persistentResized == null || resizedBitmap !== persistentResized) {
                fallbackBitmap = resizedBitmap
            }

            val pixels = cachedPixelArray?.takeIf { it.size >= inputWidth * inputHeight }
                ?: IntArray(inputWidth * inputHeight).also { cachedPixelArray = it }
            resizedBitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            val inputBuf = packNormalizedInputLocked(pixels, inputWidth * inputHeight)
            val outputBuf = cachedOutputBuffer?.apply { clear() } ?: return@synchronized null

            interp.run(inputBuf, outputBuf)
            outputBuf.rewind()

            val result = extractRegionsAndMask(outputBuf)
            result.copy(inferenceTimeMs = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(0L))
        } catch (t: Throwable) {
            Log.e(TAG, "Error running BiSeNetV2 segmentation", t)
            _state.value = DetectorState.InferenceError(t.localizedMessage ?: "Path segmentation failed", t)
            null
        } finally {
            if (fallbackBitmap != null && !fallbackBitmap.isRecycled) {
                fallbackBitmap.recycle()
            }
        }
    }

    /**
     * Rotates [source] upright by [orientationDegrees] and directly bilinear-resizes the full image
     * to [inputWidth] x [inputHeight] with no gray letterbox borders, matching upstream BiSeNetV2.
     */
    private fun rotateAndResizeDirectLocked(source: Bitmap, orientationDegrees: Int): Bitmap {
        val srcW = source.width
        val srcH = source.height
        val normalizedDegrees = ((orientationDegrees % 360) + 360) % 360
        val matrix = (cachedRotationMatrix ?: Matrix().also { cachedRotationMatrix = it }).apply { reset() }
        val uprightW: Float
        val uprightH: Float

        when (normalizedDegrees) {
            0 -> {
                uprightW = srcW.toFloat()
                uprightH = srcH.toFloat()
            }
            90 -> {
                matrix.postRotate(90f)
                matrix.postTranslate(srcH.toFloat(), 0f)
                uprightW = srcH.toFloat()
                uprightH = srcW.toFloat()
            }
            180 -> {
                matrix.postRotate(180f)
                matrix.postTranslate(srcW.toFloat(), srcH.toFloat())
                uprightW = srcW.toFloat()
                uprightH = srcH.toFloat()
            }
            270 -> {
                matrix.postRotate(270f)
                matrix.postTranslate(0f, srcW.toFloat())
                uprightW = srcH.toFloat()
                uprightH = srcW.toFloat()
            }
            else -> {
                matrix.postRotate(normalizedDegrees.toFloat())
                val bounds = (cachedBoundsRect ?: RectF().also { cachedBoundsRect = it }).apply {
                    set(0f, 0f, srcW.toFloat(), srcH.toFloat())
                }
                matrix.mapRect(bounds)
                matrix.postTranslate(-bounds.left, -bounds.top)
                uprightW = bounds.width().coerceAtLeast(1f)
                uprightH = bounds.height().coerceAtLeast(1f)
            }
        }

        matrix.postScale(inputWidth.toFloat() / uprightW, inputHeight.toFloat() / uprightH)

        val reusable = cachedInputBitmap
        val canReuse = reusable != null &&
            !reusable.isRecycled &&
            reusable.isMutable &&
            reusable.width == inputWidth &&
            reusable.height == inputHeight &&
            reusable.config == Bitmap.Config.ARGB_8888

        val destBitmap = if (canReuse) {
            reusable
        } else {
            Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
        }
        val canvas = if (canReuse && cachedInputCanvas != null) {
            cachedInputCanvas!!
        } else {
            Canvas(destBitmap)
        }
        val paint = cachedResizePaint ?: Paint(Paint.FILTER_BITMAP_FLAG).apply {
            isFilterBitmap = true
            isDither = false
        }.also { cachedResizePaint = it }

        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(source, matrix, paint)
        return destBitmap
    }

    private fun packNormalizedInputLocked(pixels: IntArray, totalPixels: Int): ByteBuffer {
        val requiredBytes = if (inputDataType == DataType.UINT8) totalPixels * 3 else totalPixels * 3 * 4
        val buf = cachedInputBuffer?.takeIf { it.capacity() >= requiredBytes }?.apply { clear() }
            ?: ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder()).also {
                cachedInputBuffer = it
            }

        if (inputDataType == DataType.UINT8) {
            when (inputLayout) {
                InputLayout.NHWC -> {
                    for (i in 0 until totalPixels) {
                        val px = pixels[i]
                        buf.put(((px shr 16) and 0xFF).toByte())
                        buf.put(((px shr 8) and 0xFF).toByte())
                        buf.put((px and 0xFF).toByte())
                    }
                }
                InputLayout.NCHW -> {
                    for (i in 0 until totalPixels) buf.put(((pixels[i] shr 16) and 0xFF).toByte())
                    for (i in 0 until totalPixels) buf.put(((pixels[i] shr 8) and 0xFF).toByte())
                    for (i in 0 until totalPixels) buf.put((pixels[i] and 0xFF).toByte())
                }
            }
        } else {
            val lutR = cachedNormLutR
            val lutG = cachedNormLutG
            val lutB = cachedNormLutB

            when (inputLayout) {
                InputLayout.NHWC -> {
                    for (i in 0 until totalPixels) {
                        val px = pixels[i]
                        buf.putFloat(lutR[(px shr 16) and 0xFF])
                        buf.putFloat(lutG[(px shr 8) and 0xFF])
                        buf.putFloat(lutB[px and 0xFF])
                    }
                }
                InputLayout.NCHW -> {
                    for (i in 0 until totalPixels) {
                        buf.putFloat(lutR[(pixels[i] shr 16) and 0xFF])
                    }
                    for (i in 0 until totalPixels) {
                        buf.putFloat(lutG[(pixels[i] shr 8) and 0xFF])
                    }
                    for (i in 0 until totalPixels) {
                        buf.putFloat(lutB[pixels[i] and 0xFF])
                    }
                }
            }
        }

        buf.flip()
        return buf
    }

    private fun extractRegionsAndMask(
        outputBuf: ByteBuffer
    ): PathSegmentationOutput {
        val gridW = config.overlayGridSize.coerceIn(16, 128)
        val gridH = config.overlayGridSize.coerceIn(16, 128)
        val maskClasses = ByteArray(gridW * gridH)

        val floatView: FloatBuffer? = if (outputDataType == DataType.FLOAT32) outputBuf.asFloatBuffer() else null
        val intView: IntBuffer? = if (outputDataType == DataType.INT32) outputBuf.asIntBuffer() else null
        val longView: LongBuffer? = if (outputDataType == DataType.INT64) outputBuf.asLongBuffer() else null

        var leftTotal = 0
        var leftFloor = 0
        var leftSidewalk = 0
        var leftRoad = 0
        var centerTotal = 0
        var centerFloor = 0
        var centerSidewalk = 0
        var centerRoad = 0
        var rightTotal = 0
        var rightFloor = 0
        var rightSidewalk = 0
        var rightRoad = 0

        for (gy in 0 until gridH) {
            val normY = (gy + 0.5f) / gridH.toFloat()
            val inRoi = normY >= config.roiTopFraction
            val oy = (normY * outputHeight).toInt().coerceIn(0, outputHeight - 1)
            val rowBase = gy * gridW

            for (gx in 0 until gridW) {
                val normX = (gx + 0.5f) / gridW.toFloat()
                val ox = (normX * outputWidth).toInt().coerceIn(0, outputWidth - 1)

                val classId = readClassId(ox, oy, outputBuf, floatView, intView, longView)
                val maskCode = when {
                    config.floorClassId >= 0 && classId == config.floorClassId -> PathSegmentationMask.CLASS_FLOOR
                    classId == config.sidewalkClassId -> PathSegmentationMask.CLASS_SIDEWALK
                    classId == config.roadClassId -> PathSegmentationMask.CLASS_ROAD
                    else -> PathSegmentationMask.CLASS_OTHER
                }
                maskClasses[rowBase + gx] = maskCode

                if (inRoi) {
                    when {
                        normX < config.leftBoundary -> {
                            leftTotal++
                            when (maskCode) {
                                PathSegmentationMask.CLASS_FLOOR -> leftFloor++
                                PathSegmentationMask.CLASS_SIDEWALK -> leftSidewalk++
                                PathSegmentationMask.CLASS_ROAD -> leftRoad++
                            }
                        }
                        normX > config.rightBoundary -> {
                            rightTotal++
                            when (maskCode) {
                                PathSegmentationMask.CLASS_FLOOR -> rightFloor++
                                PathSegmentationMask.CLASS_SIDEWALK -> rightSidewalk++
                                PathSegmentationMask.CLASS_ROAD -> rightRoad++
                            }
                        }
                        else -> {
                            centerTotal++
                            when (maskCode) {
                                PathSegmentationMask.CLASS_FLOOR -> centerFloor++
                                PathSegmentationMask.CLASS_SIDEWALK -> centerSidewalk++
                                PathSegmentationMask.CLASS_ROAD -> centerRoad++
                            }
                        }
                    }
                }
            }
        }

        return PathSegmentationOutput(
            left = toRegionStats(leftFloor, leftSidewalk, leftRoad, leftTotal),
            center = toRegionStats(centerFloor, centerSidewalk, centerRoad, centerTotal),
            right = toRegionStats(rightFloor, rightSidewalk, rightRoad, rightTotal),
            mask = PathSegmentationMask(width = gridW, height = gridH, classes = maskClasses),
            inferenceTimeMs = 0L
        )
    }

    private fun readClassId(
        ox: Int,
        oy: Int,
        rawBuf: ByteBuffer,
        floatView: FloatBuffer?,
        intView: IntBuffer?,
        longView: LongBuffer?
    ): Int {
        val planeSize = outputWidth * outputHeight
        return when (outputKind) {
            OutputKind.CLASS_MAP -> {
                val idx = oy * outputWidth + ox
                when (outputDataType) {
                    DataType.INT32 -> intView?.get(idx) ?: -1
                    DataType.INT64 -> (longView?.get(idx) ?: -1L).toInt()
                    DataType.UINT8 -> rawBuf.get(idx).toInt() and 0xFF
                    else -> -1
                }
            }
            OutputKind.NHWC_LOGITS -> {
                val fv = floatView ?: return -1
                val base = (oy * outputWidth + ox) * outputChannels
                var bestClass = -1
                var bestScore = Float.NEGATIVE_INFINITY
                for (c in 0 until outputChannels) {
                    val v = fv.get(base + c)
                    if (v > bestScore) {
                        bestScore = v
                        bestClass = c
                    }
                }
                bestClass
            }
            OutputKind.NCHW_LOGITS -> {
                val fv = floatView ?: return -1
                val pixelIdx = oy * outputWidth + ox
                var bestClass = -1
                var bestScore = Float.NEGATIVE_INFINITY
                for (c in 0 until outputChannels) {
                    val v = fv.get(c * planeSize + pixelIdx)
                    if (v > bestScore) {
                        bestScore = v
                        bestClass = c
                    }
                }
                bestClass
            }
        }
    }

    private fun toRegionStats(floorCount: Int, sidewalkCount: Int, roadCount: Int, total: Int): PathRegionStats {
        if (total <= 0) return PathRegionStats()
        return PathRegionStats(
            floorRatio = floorCount.toFloat() / total.toFloat(),
            sidewalkRatio = sidewalkCount.toFloat() / total.toFloat(),
            roadRatio = roadCount.toFloat() / total.toFloat(),
            sampleCount = total
        )
    }

    private fun loadModelFile(path: String): ByteBuffer {
        appContext.assets.openFd(path).use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                return stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    private fun loadLabelsLocked(): List<String> {
        val loaded = mutableListOf<String>()
        try {
            appContext.assets.open(config.labelPath).use { stream ->
                BufferedReader(InputStreamReader(stream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) loaded.add(trimmed)
                        line = reader.readLine()
                    }
                }
            }
            if (loaded.isNotEmpty()) return loaded
        } catch (_: Exception) {
            Log.w(TAG, "Could not load ${config.labelPath}, falling back to built-in Cityscapes 19 labels.")
        }
        return DEFAULT_CITYSCAPES_LABELS
    }

    private fun closeInterpreterLocked() {
        try {
            interpreter?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing BiSeNetV2 interpreter: ${e.localizedMessage}", e)
        } finally {
            interpreter = null
            cachedInputBuffer = null
            cachedOutputBuffer = null
            cachedPixelArray = null
            cachedInputCanvas = null
            cachedResizePaint = null
            val bmp = cachedInputBitmap
            cachedInputBitmap = null
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            cachedRotationMatrix = null
            cachedBoundsRect = null
        }
    }

    override fun close() {
        synchronized(lock) {
            closeInterpreterLocked()
            _state.value = DetectorState.Closed
        }
    }

    companion object {
        private const val TAG = "BiSeNetV2PathSegmenter"

        internal fun buildNormalizationLut(mean: Float, std: Float): FloatArray =
            if (mean == 0.5f && std == 0.5f) {
                FloatArray(256) { v -> v / 127.5f - 1.0f }
            } else {
                val inv255 = 1f / 255f
                val invStd = 1f / std
                FloatArray(256) { v -> (v * inv255 - mean) * invStd }
            }

        val DEFAULT_CITYSCAPES_LABELS = listOf(
            "road", "sidewalk", "building", "wall", "fence",
            "pole", "traffic light", "traffic sign", "vegetation", "terrain",
            "sky", "person", "rider", "car", "truck",
            "bus", "train", "motorcycle", "bicycle"
        )
    }
}
