package com.bibin.visioneye.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.util.Log
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Wraps a GPU delegate handle so [ExperimentalGpuDetectorSession] can enforce strict
 * close ordering (interpreter first, then delegate) and support fake delegates in JVM tests.
 */
interface GpuDelegateHandle : AutoCloseable {
    val nativeDelegate: Delegate?
    val activationNote: String
}

/**
 * Wraps a TensorFlow Lite interpreter bound to an experimental GPU delegate.
 */
interface GpuInterpreterHandle : AutoCloseable {
    fun validate(config: DetectorConfig): ModelValidationReport
    fun run(inputBuffer: ByteBuffer, outputArray: Array<Array<FloatArray>>)
}

/**
 * Factory/adapter around `CompatibilityList`, `GpuDelegate`, and `Interpreter` so real
 * Android execution uses TensorFlow Lite 2.16.1 GPU APIs while JVM unit tests can inject fakes.
 */
interface GpuDelegateRuntimeAdapter {
    fun checkCompatibility(precisionConfig: GpuPrecisionConfig): GpuCompatibilityResult
    fun createDelegate(precisionConfig: GpuPrecisionConfig): GpuDelegateHandle
    fun createInterpreter(modelBuffer: ByteBuffer, delegateHandle: GpuDelegateHandle, config: DetectorConfig): GpuInterpreterHandle
}

/**
 * Production TensorFlow Lite 2.16.1 GPU delegate runtime adapter.
 *
 * Uses `CompatibilityList`, `GpuDelegate`, and `GpuDelegateFactory.Options` strictly from
 * `org.tensorflow:tensorflow-lite-gpu:2.16.1` and `org.tensorflow:tensorflow-lite-gpu-api:2.16.1`.
 */
class DefaultTfliteGpuRuntimeAdapter : GpuDelegateRuntimeAdapter {

    override fun checkCompatibility(precisionConfig: GpuPrecisionConfig): GpuCompatibilityResult {
        val threadName = Thread.currentThread().name
        return try {
            CompatibilityList().use { compatList ->
                val supported = compatList.isDelegateSupportedOnThisDevice
                val bestOpts = if (supported) compatList.bestOptionsForThisDevice else null
                val forceBackend = bestOpts?.forceBackend?.name ?: precisionConfig.forceBackend
                GpuCompatibilityResult(
                    isSupported = supported,
                    checkedOnThread = threadName,
                    precisionConfig = precisionConfig.copy(forceBackend = forceBackend),
                    details = if (supported) {
                        "CompatibilityList supported=true (forceBackend=$forceBackend)"
                    } else {
                        "CompatibilityList supported=false on this device/driver"
                    }
                )
            }
        } catch (e: LinkageError) {
            GpuCompatibilityResult(
                isSupported = false,
                checkedOnThread = threadName,
                precisionConfig = precisionConfig,
                details = "Native GPU delegate library unavailable",
                errorMessage = e.localizedMessage ?: e.javaClass.simpleName
            )
        } catch (e: Exception) {
            GpuCompatibilityResult(
                isSupported = false,
                checkedOnThread = threadName,
                precisionConfig = precisionConfig,
                details = "CompatibilityList check failed",
                errorMessage = e.localizedMessage ?: e.javaClass.simpleName
            )
        }
    }

    override fun createDelegate(precisionConfig: GpuPrecisionConfig): GpuDelegateHandle {
        val options = CompatibilityList().use { compatList ->
            if (compatList.isDelegateSupportedOnThisDevice) {
                compatList.bestOptionsForThisDevice
            } else {
                GpuDelegate.Options()
            }
        }.apply {
            setPrecisionLossAllowed(precisionConfig.precisionLossAllowed)
            setQuantizedModelsAllowed(precisionConfig.quantizedModelsAllowed)
            setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
        }
        val delegate = GpuDelegate(options)
        val note = "GpuDelegate created (forceBackend=${options.forceBackend.name}, " +
            "precisionLossAllowed=${options.isPrecisionLossAllowed}, " +
            "quantizedModelsAllowed=${options.areQuantizedModelsAllowed()}, " +
            "inferencePreference=${options.inferencePreference}; partial CPU fallback ops Unavailable in Java API)"
        return object : GpuDelegateHandle {
            override val nativeDelegate: Delegate = delegate
            override val activationNote: String = note
            override fun close() {
                delegate.close()
            }
        }
    }

    override fun createInterpreter(
        modelBuffer: ByteBuffer,
        delegateHandle: GpuDelegateHandle,
        config: DetectorConfig
    ): GpuInterpreterHandle {
        val delegate = requireNotNull(delegateHandle.nativeDelegate) {
            "GpuDelegateHandle must provide a non-null Delegate"
        }
        val interpOptions = Interpreter.Options().apply {
            setNumThreads(config.numThreads.coerceIn(1, 16))
            addDelegate(delegate)
        }
        val interp = Interpreter(modelBuffer, interpOptions)
        return object : GpuInterpreterHandle {
            override fun validate(config: DetectorConfig): ModelValidationReport =
                ModelValidator.validate(interp, config)

            override fun run(inputBuffer: ByteBuffer, outputArray: Array<Array<FloatArray>>) {
                interp.run(inputBuffer, outputArray)
            }

            override fun close() {
                interp.close()
            }
        }
    }
}

/**
 * Isolated developer-only experimental GPU inference session with strict single-thread affinity.
 *
 * All GPU native operations — `CompatibilityList` query, `GpuDelegate` creation, `Interpreter`
 * creation & validation, `interpreter.run(...)`, and resource closure (`interpreter.close()` before
 * `delegate.close()`) — execute exclusively on [gpuExecutor].
 *
 * Production CPU obstacle detection ([YoloV8Detector]) remains completely separate and untouched.
 */
class ExperimentalGpuDetectorSession(
    context: Context,
    val config: DetectorConfig = DetectorConfig(),
    val precisionConfig: GpuPrecisionConfig = GpuPrecisionConfig(precisionLossAllowed = false),
    private val runtimeAdapter: GpuDelegateRuntimeAdapter = DefaultTfliteGpuRuntimeAdapter(),
    private val gpuExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisionEye-ExperimentalGpu").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    },
    private val modelBufferLoader: (Context, String) -> Pair<ByteBuffer, Long> = { ctx, path ->
        YoloOutputDecoder.loadModelBuffer(ctx, path)
    },
    private val labelsLoader: (Context, String) -> List<String> = { ctx, path ->
        YoloOutputDecoder.loadLabels(ctx, path)
    },
    private val framePreprocessorOverride: ((Bitmap, Int, DetectorConfig, TensorPreparationScratchBuffers) -> PreparedInputSnapshot)? = null
) : ExperimentalInferenceSession {

    data class PreparedInputSnapshot(
        val inputBuffer: ByteBuffer,
        val transform: LetterboxTransform,
        val rotationPreprocessNs: Long = 0L,
        val pixelExtractionNs: Long = 0L,
        val rgbNormalizeAndPackNs: Long = 0L,
        val bulkBufferTransferNs: Long = 0L
    )

    private val appContext = context.applicationContext
    override val backend: InferenceBackend = InferenceBackend.GPU

    // Owned exclusively by gpuExecutor thread:
    private var ownerThreadId: Long? = null
    private var ownerThreadName: String? = null
    private var delegateHandle: GpuDelegateHandle? = null
    private var interpreterHandle: GpuInterpreterHandle? = null
    private var labels: List<String> = emptyList()
    private val scratchBuffers = TensorPreparationScratchBuffers()
    private var cachedOutputArray: Array<Array<FloatArray>>? = null
    private var outputShape: IntArray = intArrayOf(1, 84, 8400)
    private var isChannelsFirst: Boolean = true
    private var outputDim1: Int = 84
    private var outputDim2: Int = 8400

    private val isShutdown = AtomicBoolean(false)
    private val statusRef = AtomicReference(
        BackendExecutionStatus(
            requestedBackend = InferenceBackend.CPU,
            activeBackend = InferenceBackend.CPU,
            initState = BackendInitializationState.UNINITIALIZED,
            cpuThreadCount = config.numThreads,
            precisionConfig = precisionConfig.formatSummary()
        )
    )

    override fun isReady(): Boolean {
        val status = statusRef.get()
        return status.initState == BackendInitializationState.READY &&
            status.activeBackend == InferenceBackend.GPU &&
            !isShutdown.get()
    }

    override fun statusSnapshot(): BackendExecutionStatus = statusRef.get()

    fun scratchMemoryBytes(): Long = submitOnOwnerThread("scratchMemoryBytes") {
        val outBytes = cachedOutputArray?.let { out ->
            out.size.toLong() * out[0].size.toLong() * out[0][0].size.toLong() * Float.SIZE_BYTES.toLong()
        } ?: 0L
        scratchBuffers.estimatedTotalScratchBytes() + outBytes
    }

    /**
     * Checks device GPU delegate compatibility on the GPU owner thread without creating
     * an active interpreter session. Safe to call from any non-blocked caller.
     */
    fun checkCompatibility(): GpuCompatibilityResult {
        if (isShutdown.get()) {
            return GpuCompatibilityResult(
                isSupported = false,
                checkedOnThread = "Shutdown",
                precisionConfig = precisionConfig,
                details = "Experimental GPU session is shut down"
            )
        }
        return submitOnOwnerThread("checkCompatibility") {
            val result = runtimeAdapter.checkCompatibility(precisionConfig)
            val cur = statusRef.get()
            statusRef.set(
                cur.copy(
                    compatibilityResult = result,
                    ownerThreadName = ownerThreadName,
                    initState = if (!result.isSupported && cur.initState == BackendInitializationState.UNINITIALIZED) {
                        BackendInitializationState.UNSUPPORTED
                    } else {
                        cur.initState
                    },
                    failureCategory = if (!result.isSupported && cur.failureCategory == GpuFailureCategory.NONE) {
                        GpuFailureCategory.DEVICE_UNSUPPORTED
                    } else {
                        cur.failureCategory
                    },
                    failureReason = if (!result.isSupported && cur.failureReason == null) {
                        result.errorMessage ?: result.details
                    } else {
                        cur.failureReason
                    }
                )
            )
            result
        }
    }

    /**
     * Initializes `GpuDelegate` + `Interpreter` + `ModelValidator` strictly on the dedicated GPU
     * owner thread. Never promotes GPU to active unless validation passes completely.
     */
    fun initializeSession(): BackendExecutionStatus {
        if (isShutdown.get()) {
            return BackendExecutionStatus(
                requestedBackend = InferenceBackend.GPU,
                activeBackend = InferenceBackend.CPU,
                initState = BackendInitializationState.CLOSED,
                cpuThreadCount = config.numThreads,
                failureCategory = GpuFailureCategory.DELEGATE_INIT_FAILED,
                failureReason = "Experimental GPU session already shut down"
            )
        }
        statusRef.set(
            statusRef.get().copy(
                requestedBackend = InferenceBackend.GPU,
                activeBackend = InferenceBackend.CPU,
                initState = BackendInitializationState.INITIALIZING,
                failureCategory = GpuFailureCategory.NONE,
                failureReason = null
            )
        )

        return submitOnOwnerThread("initializeSession") {
            val startNs = System.nanoTime()
            closeResourcesOnOwnerThread()

            val compat = runtimeAdapter.checkCompatibility(precisionConfig)
            if (!compat.isSupported) {
                val failStatus = BackendExecutionStatus(
                    requestedBackend = InferenceBackend.GPU,
                    activeBackend = InferenceBackend.CPU,
                    initState = BackendInitializationState.UNSUPPORTED,
                    cpuThreadCount = config.numThreads,
                    compatibilityResult = compat,
                    precisionConfig = precisionConfig.formatSummary(),
                    delegateActivationResult = "Not created (device unsupported)",
                    failureCategory = GpuFailureCategory.DEVICE_UNSUPPORTED,
                    failureReason = compat.errorMessage ?: compat.details,
                    ownerThreadName = ownerThreadName,
                    initializationDurationMs = (System.nanoTime() - startNs) / 1_000_000.0
                )
                statusRef.set(failStatus)
                return@submitOnOwnerThread failStatus
            }

            if (labels.isEmpty()) {
                labels = labelsLoader(appContext, config.labelPath)
            }

            val modelBuffer = try {
                modelBufferLoader(appContext, config.modelPath).first
            } catch (e: Exception) {
                val failStatus = BackendExecutionStatus(
                    requestedBackend = InferenceBackend.GPU,
                    activeBackend = InferenceBackend.CPU,
                    initState = BackendInitializationState.FAILED,
                    cpuThreadCount = config.numThreads,
                    compatibilityResult = compat,
                    precisionConfig = precisionConfig.formatSummary(),
                    delegateActivationResult = "Failed before delegate creation (model load error)",
                    failureCategory = GpuFailureCategory.INTERPRETER_INIT_FAILED,
                    failureReason = "Failed to load model asset '${config.modelPath}': ${e.localizedMessage ?: e.javaClass.simpleName}",
                    ownerThreadName = ownerThreadName,
                    initializationDurationMs = (System.nanoTime() - startNs) / 1_000_000.0
                )
                statusRef.set(failStatus)
                return@submitOnOwnerThread failStatus
            }

            val createdDelegate = try {
                runtimeAdapter.createDelegate(precisionConfig)
            } catch (e: LinkageError) {
                val failStatus = buildFailedInitStatus(
                    compat, GpuFailureCategory.DELEGATE_INIT_FAILED,
                    "Native GPU delegate load failed: ${e.localizedMessage ?: e.javaClass.simpleName}",
                    "Delegate creation failed", startNs
                )
                statusRef.set(failStatus)
                return@submitOnOwnerThread failStatus
            } catch (e: Exception) {
                val failStatus = buildFailedInitStatus(
                    compat, GpuFailureCategory.DELEGATE_INIT_FAILED,
                    "GPU delegate creation failed: ${e.localizedMessage ?: e.javaClass.simpleName}",
                    "Delegate creation failed", startNs
                )
                statusRef.set(failStatus)
                return@submitOnOwnerThread failStatus
            }

            var createdInterpreter: GpuInterpreterHandle? = null
            try {
                createdInterpreter = runtimeAdapter.createInterpreter(modelBuffer, createdDelegate, config)
                val validation = createdInterpreter.validate(config)
                if (!validation.isValid) {
                    val reason = "${validation.failureReason ?: "Model schema mismatch"} (${validation.formatSummary()})"
                    closeHandleOrder(createdInterpreter, createdDelegate)
                    val failStatus = buildFailedInitStatus(
                        compat, GpuFailureCategory.MODEL_SCHEMA_INVALID,
                        reason, "Interpreter created but schema validation rejected", startNs
                    )
                    statusRef.set(failStatus)
                    return@submitOnOwnerThread failStatus
                }

                if (validation.outputShapes.isNotEmpty()) {
                    outputShape = validation.outputShapes[0]
                }
                outputDim1 = outputShape[1]
                outputDim2 = outputShape[2]
                isChannelsFirst = outputDim1 < outputDim2

                val pixelCount = config.inputWidth * config.inputHeight
                scratchBuffers.ensurePixelArray(pixelCount)
                scratchBuffers.ensureFloatArray(config.inputElementCount)
                scratchBuffers.ensureDirectByteBuffer(config.inputByteCount)
                ensureOutputArrayOnOwnerThread()

                delegateHandle = createdDelegate
                interpreterHandle = createdInterpreter

                val initMs = (System.nanoTime() - startNs) / 1_000_000.0
                val readyStatus = BackendExecutionStatus(
                    requestedBackend = InferenceBackend.GPU,
                    activeBackend = InferenceBackend.GPU,
                    initState = BackendInitializationState.READY,
                    cpuThreadCount = config.numThreads,
                    compatibilityResult = compat,
                    precisionConfig = precisionConfig.formatSummary(),
                    delegateActivationResult = createdDelegate.activationNote,
                    failureCategory = GpuFailureCategory.NONE,
                    failureReason = null,
                    ownerThreadName = ownerThreadName,
                    initializationDurationMs = initMs
                )
                statusRef.set(readyStatus)
                return@submitOnOwnerThread readyStatus
            } catch (e: LinkageError) {
                closeHandleOrder(createdInterpreter, createdDelegate)
                val failStatus = buildFailedInitStatus(
                    compat, GpuFailureCategory.DELEGATION_FAILED,
                    "GPU delegation link error: ${e.localizedMessage ?: e.javaClass.simpleName}",
                    "Delegation failed", startNs
                )
                statusRef.set(failStatus)
                return@submitOnOwnerThread failStatus
            } catch (e: Exception) {
                closeHandleOrder(createdInterpreter, createdDelegate)
                val failStatus = buildFailedInitStatus(
                    compat, GpuFailureCategory.DELEGATION_FAILED,
                    "GPU interpreter/delegation failed: ${e.localizedMessage ?: e.javaClass.simpleName}",
                    "Delegation failed", startNs
                )
                statusRef.set(failStatus)
                return@submitOnOwnerThread failStatus
            }
        }
    }

    override fun detectWithTimings(bitmap: Bitmap, orientationDegrees: Int): BackendInferenceOutcome =
        runInferenceInternal(bitmap, orientationDegrees, captureRawForVerification = false)

    fun detectForVerification(bitmap: Bitmap, orientationDegrees: Int = 0): BackendInferenceOutcome =
        runInferenceInternal(bitmap, orientationDegrees, captureRawForVerification = true)

    private fun runInferenceInternal(
        bitmap: Bitmap,
        orientationDegrees: Int,
        captureRawForVerification: Boolean
    ): BackendInferenceOutcome {
        if (isShutdown.get()) {
            return BackendInferenceOutcome(
                backend = InferenceBackend.GPU,
                success = false,
                timedResult = DetectorTimedResult(detections = emptyList()),
                failureCategory = GpuFailureCategory.INFERENCE_FAILED,
                errorMessage = "GPU session is shut down"
            )
        }
        return submitOnOwnerThread("runInference") {
            val interp = interpreterHandle
            val status = statusRef.get()
            if (interp == null || status.initState != BackendInitializationState.READY) {
                return@submitOnOwnerThread BackendInferenceOutcome(
                    backend = InferenceBackend.GPU,
                    success = false,
                    timedResult = DetectorTimedResult(detections = emptyList()),
                    failureCategory = status.failureCategory.takeIf { it != GpuFailureCategory.NONE }
                        ?: GpuFailureCategory.INTERPRETER_INIT_FAILED,
                    errorMessage = status.failureReason ?: "Experimental GPU session is not ready"
                )
            }
            if (bitmap.isRecycled) {
                return@submitOnOwnerThread BackendInferenceOutcome(
                    backend = InferenceBackend.GPU,
                    success = false,
                    timedResult = DetectorTimedResult(detections = emptyList()),
                    failureCategory = GpuFailureCategory.INFERENCE_FAILED,
                    errorMessage = "Input bitmap is recycled"
                )
            }

            val totalStartNs = System.nanoTime()
            try {
                val rotationPreprocessNs: Long
                val inputBuffer: ByteBuffer
                val transform: LetterboxTransform
                val outputArray: Array<Array<FloatArray>>
                val outputBufferPrepNs: Long
                val tensorPrepNs: Long

                if (framePreprocessorOverride != null) {
                    val prep = framePreprocessorOverride.invoke(bitmap, orientationDegrees, config, scratchBuffers)
                    rotationPreprocessNs = prep.rotationPreprocessNs
                    scratchBuffers.lastPixelExtractionNs = prep.pixelExtractionNs
                    scratchBuffers.lastRgbNormalizeAndPackNs = prep.rgbNormalizeAndPackNs
                    scratchBuffers.lastBulkBufferTransferNs = prep.bulkBufferTransferNs
                    inputBuffer = prep.inputBuffer
                    transform = prep.transform
                    val outputPrepStartNs = System.nanoTime()
                    outputArray = ensureOutputArrayOnOwnerThread()
                    val outputPrepEndNs = System.nanoTime()
                    outputBufferPrepNs = (outputPrepEndNs - outputPrepStartNs).coerceAtLeast(0L)
                    tensorPrepNs = outputBufferPrepNs
                } else {
                    val rotStartNs = System.nanoTime()
                    val uprightBitmap = ImagePreprocessor.rotateBitmap(bitmap, orientationDegrees)
                    val letterboxed = ImagePreprocessor.letterbox(
                        uprightBitmap = uprightBitmap,
                        targetWidth = config.inputWidth,
                        targetHeight = config.inputHeight
                    )
                    transform = letterboxed.second
                    rotationPreprocessNs = (System.nanoTime() - rotStartNs).coerceAtLeast(0L)

                    scratchBuffers.resetLastTimings()
                    val tensorPrepStartNs = System.nanoTime()
                    inputBuffer = ImagePreprocessor.bitmapToFloatBuffer(
                        bitmap = letterboxed.first,
                        layout = config.inputLayout,
                        strategy = TensorPackingStrategy.OPTIMIZED_BULK,
                        scratchBuffers = scratchBuffers
                    )
                    val outputPrepStartNs = System.nanoTime()
                    outputArray = ensureOutputArrayOnOwnerThread()
                    val outputPrepEndNs = System.nanoTime()
                    outputBufferPrepNs = (outputPrepEndNs - outputPrepStartNs).coerceAtLeast(0L)
                    tensorPrepNs = (outputPrepEndNs - tensorPrepStartNs).coerceAtLeast(0L)
                }

                val inputSnapshot = if (captureRawForVerification) {
                    val dup = inputBuffer.duplicate().order(inputBuffer.order())
                    ByteBuffer.allocateDirect(dup.remaining()).order(ByteOrder.nativeOrder()).apply {
                        put(dup)
                        flip()
                    }
                } else {
                    null
                }

                val interpStartNs = System.nanoTime()
                interp.run(inputBuffer, outputArray)
                val interpreterNs = (System.nanoTime() - interpStartNs).coerceAtLeast(0L)

                val outputCheck = YoloOutputDecoder.validateOutputTensor(outputArray, outputDim1, outputDim2)
                val rawFlat = if (captureRawForVerification) {
                    YoloOutputDecoder.flattenOutputTensor(outputArray)
                } else {
                    null
                }

                if (!outputCheck.isValid) {
                    markInferenceFailure(outputCheck.failureCategory, outputCheck.failureReason ?: "Invalid GPU output")
                    return@submitOnOwnerThread BackendInferenceOutcome(
                        backend = InferenceBackend.GPU,
                        success = false,
                        timedResult = DetectorTimedResult(
                            detections = emptyList(),
                            rotationPreprocessNs = rotationPreprocessNs,
                            tensorPrepNs = tensorPrepNs,
                            interpreterNs = interpreterNs,
                            detectorTotalNs = (System.nanoTime() - totalStartNs).coerceAtLeast(0L)
                        ),
                        failureCategory = outputCheck.failureCategory,
                        errorMessage = outputCheck.failureReason,
                        inputBufferSnapshot = inputSnapshot,
                        outputShape = outputShape.toList(),
                        rawOutputValues = rawFlat,
                        nonFiniteOutputCount = outputCheck.nonFiniteCount
                    )
                }

                val decodeStartNs = System.nanoTime()
                val candidates = YoloOutputDecoder.decodeYoloOutput(
                    output = outputArray[0],
                    isChannelsFirst = isChannelsFirst,
                    outputDim1 = outputDim1,
                    outputDim2 = outputDim2,
                    transform = transform,
                    config = config
                )
                val decodeNs = (System.nanoTime() - decodeStartNs).coerceAtLeast(0L)

                val nmsStartNs = System.nanoTime()
                val detections = YoloOutputDecoder.applyNms(candidates, labels, config)
                val nmsNs = (System.nanoTime() - nmsStartNs).coerceAtLeast(0L)

                val totalNs = (System.nanoTime() - totalStartNs).coerceAtLeast(0L)
                BackendInferenceOutcome(
                    backend = InferenceBackend.GPU,
                    success = true,
                    timedResult = DetectorTimedResult(
                        detections = detections,
                        rotationPreprocessNs = rotationPreprocessNs,
                        tensorPrepNs = tensorPrepNs,
                        pixelExtractionNs = scratchBuffers.lastPixelExtractionNs,
                        rgbNormalizeAndPackNs = scratchBuffers.lastRgbNormalizeAndPackNs,
                        bulkBufferTransferNs = scratchBuffers.lastBulkBufferTransferNs,
                        outputBufferPrepNs = outputBufferPrepNs,
                        interpreterNs = interpreterNs,
                        decodeNs = decodeNs,
                        nmsNs = nmsNs,
                        detectorTotalNs = totalNs
                    ),
                    inputBufferSnapshot = inputSnapshot,
                    outputShape = outputShape.toList(),
                    rawOutputValues = rawFlat,
                    nonFiniteOutputCount = 0
                )
            } catch (e: Exception) {
                val reason = "GPU inference error: ${e.localizedMessage ?: e.javaClass.simpleName}"
                Log.e(TAG, reason, e)
                markInferenceFailure(GpuFailureCategory.INFERENCE_FAILED, reason)
                BackendInferenceOutcome(
                    backend = InferenceBackend.GPU,
                    success = false,
                    timedResult = DetectorTimedResult(
                        detections = emptyList(),
                        detectorTotalNs = (System.nanoTime() - totalStartNs).coerceAtLeast(0L)
                    ),
                    failureCategory = GpuFailureCategory.INFERENCE_FAILED,
                    errorMessage = reason
                )
            }
        }
    }

    /**
     * Releases the GPU interpreter (first) and delegate (second) strictly on the GPU owner thread.
     * Safe to call from any thread; avoids blocking if called from the Android main thread.
     */
    fun closeSession(timeoutMs: Long = 3_000L): Boolean {
        if (isShutdown.get()) return true
        val isMainThread = runCatching {
            Looper.getMainLooper()?.let { it === Looper.myLooper() } == true
        }.getOrDefault(false)

        if (isMainThread) {
            gpuExecutor.execute { closeResourcesOnOwnerThread(markClosed = true) }
            return true
        }
        return try {
            gpuExecutor.submit(Callable {
                closeResourcesOnOwnerThread(markClosed = true)
                true
            }).get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.e(TAG, "Timed out or failed closing GPU session on owner thread", e)
            false
        }
    }

    /**
     * Permanently releases GPU resources and shuts down the dedicated GPU owner executor.
     */
    fun shutdown(timeoutMs: Long = 3_000L) {
        if (!isShutdown.compareAndSet(false, true)) return
        val isMainThread = runCatching {
            Looper.getMainLooper()?.let { it === Looper.myLooper() } == true
        }.getOrDefault(false)
        if (isMainThread) {
            gpuExecutor.execute {
                closeResourcesOnOwnerThread(markClosed = true)
                gpuExecutor.shutdown()
            }
        } else {
            runCatching {
                gpuExecutor.submit { closeResourcesOnOwnerThread(markClosed = true) }
                    .get(timeoutMs, TimeUnit.MILLISECONDS)
            }
            gpuExecutor.shutdown()
        }
    }

    private fun <T> submitOnOwnerThread(opName: String, block: () -> T): T {
        val currentThread = Thread.currentThread()
        if (ownerThreadId != null && currentThread.id == ownerThreadId) {
            return block()
        }
        val future = gpuExecutor.submit(Callable {
            val thread = Thread.currentThread()
            val recordedId = ownerThreadId
            if (recordedId == null) {
                ownerThreadId = thread.id
                ownerThreadName = thread.name
            } else if (recordedId != thread.id) {
                throw IllegalStateException(
                    "GPU thread affinity violation during $opName: expected threadId=$recordedId ($ownerThreadName), " +
                        "got threadId=${thread.id} (${thread.name})"
                )
            }
            block()
        })
        return future.get()
    }

    private fun assertOwnerThread(opName: String) {
        val current = Thread.currentThread()
        val expected = ownerThreadId
        check(expected != null && current.id == expected) {
            "GPU thread affinity violation in $opName: expected=$expected ($ownerThreadName), actual=${current.id} (${current.name})"
        }
    }

    private fun ensureOutputArrayOnOwnerThread(): Array<Array<FloatArray>> {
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

    private fun closeResourcesOnOwnerThread(markClosed: Boolean = false) {
        assertOwnerThread("closeResourcesOnOwnerThread")
        closeHandleOrder(interpreterHandle, delegateHandle)
        interpreterHandle = null
        delegateHandle = null
        scratchBuffers.clear()
        cachedOutputArray = null
        if (markClosed) {
            val prev = statusRef.get()
            statusRef.set(
                prev.copy(
                    activeBackend = InferenceBackend.CPU,
                    initState = BackendInitializationState.CLOSED,
                    ownerThreadName = ownerThreadName
                )
            )
        }
    }

    private fun closeHandleOrder(
        interp: GpuInterpreterHandle?,
        delegate: GpuDelegateHandle?
    ) {
        try {
            interp?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing GPU interpreter", e)
        } finally {
            try {
                delegate?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing GPU delegate", e)
            }
        }
    }

    private fun buildFailedInitStatus(
        compat: GpuCompatibilityResult,
        category: GpuFailureCategory,
        reason: String,
        delegateNote: String,
        startNs: Long
    ): BackendExecutionStatus = BackendExecutionStatus(
        requestedBackend = InferenceBackend.GPU,
        activeBackend = InferenceBackend.CPU,
        initState = BackendInitializationState.FAILED,
        cpuThreadCount = config.numThreads,
        compatibilityResult = compat,
        precisionConfig = precisionConfig.formatSummary(),
        delegateActivationResult = delegateNote,
        failureCategory = category,
        failureReason = reason,
        ownerThreadName = ownerThreadName,
        initializationDurationMs = (System.nanoTime() - startNs) / 1_000_000.0
    )

    private fun markInferenceFailure(category: GpuFailureCategory, reason: String) {
        val prev = statusRef.get()
        statusRef.set(
            prev.copy(
                activeBackend = InferenceBackend.CPU,
                initState = BackendInitializationState.FAILED,
                failureCategory = category,
                failureReason = reason
            )
        )
    }

    companion object {
        private const val TAG = "ExpGpuDetectorSession"
    }
}
