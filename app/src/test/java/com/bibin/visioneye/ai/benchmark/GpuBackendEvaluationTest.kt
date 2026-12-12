package com.bibin.visioneye.ai.benchmark

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import com.bibin.visioneye.ai.BackendExecutionStatus
import com.bibin.visioneye.ai.BackendInferenceOutcome
import com.bibin.visioneye.ai.BackendInitializationState
import com.bibin.visioneye.ai.BoundingBox
import com.bibin.visioneye.ai.Detection
import com.bibin.visioneye.ai.DetectorConfig
import com.bibin.visioneye.ai.DetectorState
import com.bibin.visioneye.ai.DetectorStatusCode
import com.bibin.visioneye.ai.DetectorTimedResult
import com.bibin.visioneye.ai.ExperimentalGpuDetectorSession
import com.bibin.visioneye.ai.GpuCompatibilityResult
import com.bibin.visioneye.ai.GpuDelegateHandle
import com.bibin.visioneye.ai.GpuDelegateRuntimeAdapter
import com.bibin.visioneye.ai.GpuFailureCategory
import com.bibin.visioneye.ai.GpuInterpreterHandle
import com.bibin.visioneye.ai.GpuPrecisionConfig
import com.bibin.visioneye.ai.HorizontalPosition
import com.bibin.visioneye.ai.InferenceBackend
import com.bibin.visioneye.ai.LetterboxTransform
import com.bibin.visioneye.ai.ModelValidationReport
import com.bibin.visioneye.ai.ObjectDetector
import com.bibin.visioneye.ai.TensorLayout
import com.bibin.visioneye.ai.TensorPackingStrategy
import com.bibin.visioneye.ai.YoloFrameAnalyzer
import com.bibin.visioneye.ai.YoloOutputDecoder
import com.bibin.visioneye.camera.CapturedInMemoryFrame
import com.bibin.visioneye.camera.FrameAnalysisDispatcher
import com.bibin.visioneye.camera.FrameScheduler
import com.bibin.visioneye.camera.frame.CameraFrame
import com.bibin.visioneye.camera.frame.CameraFrameMetadata
import com.bibin.visioneye.camera.frame.CameraFramePixelFormat
import com.bibin.visioneye.camera.frame.CameraFrameSource
import com.bibin.visioneye.camera.frame.FrameBufferOwnership
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Delegate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GpuBackendEvaluationTest {

    private fun fakeContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun allocateTestBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun testThermalSnapshot(elapsedMs: Long = 100L, thermalCode: Int = 0, label: String = "NONE") =
        DeviceThermalSnapshot(
            capturedAtElapsedMs = elapsedMs,
            thermalStatusCode = thermalCode,
            thermalStatusLabel = label,
            batteryLevelPercent = 82,
            isCharging = false,
            batteryStatusLabel = "DISCHARGING",
            batteryTempCelsius = 31.4f,
            deviceModel = "Test POCO F5",
            androidRelease = "15",
            sdkInt = 35,
            supportedAbis = listOf("arm64-v8a")
        )

    private class FakeGpuRuntimeAdapter(
        var deviceSupported: Boolean = true,
        var failDelegateCreate: Boolean = false,
        var failInterpreterCreate: Boolean = false,
        var schemaValid: Boolean = true,
        var failOnRunNumber: Int? = null,
        var emitNonFiniteOnRun: Boolean = false,
        var emitInvalidOutputRowOnRun: Boolean = false,
        var sleepPerRunMs: Long = 0L,
        var populateOutput: (Array<Array<FloatArray>>) -> Unit = { out ->
            // Single high-confidence central chair (classId=56)
            out[0][0][0] = 320f
            out[0][1][0] = 320f
            out[0][2][0] = 160f
            out[0][3][0] = 240f
            out[0][4 + 56][0] = 0.87f
        }
    ) : GpuDelegateRuntimeAdapter {
        val lifecycleEvents = CopyOnWriteArrayList<String>()
        val threadIdsObserved = CopyOnWriteArrayList<Long>()
        val runCount = AtomicInteger(0)

        override fun checkCompatibility(precisionConfig: GpuPrecisionConfig): GpuCompatibilityResult {
            threadIdsObserved.add(Thread.currentThread().id)
            lifecycleEvents.add("checkCompatibility")
            return GpuCompatibilityResult(
                isSupported = deviceSupported,
                checkedOnThread = Thread.currentThread().name,
                precisionConfig = precisionConfig,
                details = if (deviceSupported) "Fake GPU supported" else "Fake GPU unsupported"
            )
        }

        override fun createDelegate(precisionConfig: GpuPrecisionConfig): GpuDelegateHandle {
            threadIdsObserved.add(Thread.currentThread().id)
            lifecycleEvents.add("createDelegate")
            if (failDelegateCreate) {
                throw IllegalStateException("Simulated GpuDelegate init failure")
            }
            return object : GpuDelegateHandle {
                override val nativeDelegate: Delegate? = null
                override val activationNote: String = "FakeGpuDelegate(precisionLoss=${precisionConfig.precisionLossAllowed})"
                override fun close() {
                    threadIdsObserved.add(Thread.currentThread().id)
                    lifecycleEvents.add("delegate.close")
                }
            }
        }

        override fun createInterpreter(
            modelBuffer: ByteBuffer,
            delegateHandle: GpuDelegateHandle,
            config: DetectorConfig
        ): GpuInterpreterHandle {
            threadIdsObserved.add(Thread.currentThread().id)
            lifecycleEvents.add("createInterpreter")
            if (failInterpreterCreate) {
                throw IllegalStateException("Simulated GPU Interpreter delegation failure")
            }
            return object : GpuInterpreterHandle {
                override fun validate(config: DetectorConfig): ModelValidationReport {
                    threadIdsObserved.add(Thread.currentThread().id)
                    lifecycleEvents.add("validate")
                    return if (schemaValid) {
                        ModelValidationReport(
                            isLoaded = true,
                            isValid = true,
                            statusCode = DetectorStatusCode.MODEL_READY,
                            inputTensorCount = 1,
                            inputShapes = listOf(intArrayOf(1, 3, 640, 640)),
                            inputDataTypes = listOf(DataType.FLOAT32),
                            outputTensorCount = 1,
                            outputShapes = listOf(intArrayOf(1, 84, 8400)),
                            outputDataTypes = listOf(DataType.FLOAT32)
                        )
                    } else {
                        ModelValidationReport(
                            isLoaded = true,
                            isValid = false,
                            statusCode = DetectorStatusCode.MODEL_SCHEMA_MISMATCH,
                            inputTensorCount = 1,
                            outputTensorCount = 1,
                            failureReason = "Simulated NCHW/GPU schema mismatch"
                        )
                    }
                }

                override fun run(inputBuffer: ByteBuffer, outputArray: Array<Array<FloatArray>>) {
                    threadIdsObserved.add(Thread.currentThread().id)
                    lifecycleEvents.add("interpreter.run")
                    if (sleepPerRunMs > 0L) Thread.sleep(sleepPerRunMs)
                    val n = runCount.incrementAndGet()
                    if (failOnRunNumber != null && n >= failOnRunNumber!!) {
                        throw RuntimeException("Simulated GPU inference failure #$n")
                    }
                    for (r in outputArray[0]) {
                        r.fill(0f)
                    }
                    populateOutput(outputArray)
                    if (emitNonFiniteOnRun) {
                        outputArray[0][4 + 56][1] = Float.NaN
                    }
                    if (emitInvalidOutputRowOnRun) {
                        outputArray[0][0] = FloatArray(10)
                    }
                }

                override fun close() {
                    threadIdsObserved.add(Thread.currentThread().id)
                    lifecycleEvents.add("interpreter.close")
                }
            }
        }
    }

    private fun createTestGpuSession(
        adapter: FakeGpuRuntimeAdapter,
        config: DetectorConfig = DetectorConfig(numThreads = 4)
    ): ExperimentalGpuDetectorSession {
        val dummyBuf = ByteBuffer.allocateDirect(16)
        val inputFloats = config.inputElementCount
        val inputBytes = config.inputByteCount
        return ExperimentalGpuDetectorSession(
            context = fakeContext(),
            config = config,
            precisionConfig = GpuPrecisionConfig(precisionLossAllowed = false),
            runtimeAdapter = adapter,
            gpuExecutor = Executors.newSingleThreadExecutor { r ->
                Thread(r, "Test-ExperimentalGpu")
            },
            modelBufferLoader = { _, _ -> dummyBuf to 12_841_243L },
            labelsLoader = { _, _ -> List(80) { idx -> if (idx == 56) "chair" else "class_$idx" } },
            framePreprocessorOverride = { _, _, cfg, _ ->
                val direct = ByteBuffer.allocateDirect(inputBytes).order(ByteOrder.nativeOrder())
                val view = direct.asFloatBuffer()
                for (i in 0 until inputFloats) {
                    view.put(i, 0.5f)
                }
                direct.position(0)
                direct.limit(inputBytes)
                ExperimentalGpuDetectorSession.PreparedInputSnapshot(
                    inputBuffer = direct,
                    transform = LetterboxTransform(
                        scale = 1f,
                        padX = 0f,
                        padY = 0f,
                        originalWidth = cfg.inputWidth,
                        originalHeight = cfg.inputHeight,
                        targetWidth = cfg.inputWidth,
                        targetHeight = cfg.inputHeight
                    )
                )
            }
        )
    }

    private class FakeCpuObjectDetector(
        override val config: DetectorConfig = DetectorConfig(numThreads = 4),
        private val sleepPerDetectMs: Long = 0L
    ) : ObjectDetector {
        private val _state = MutableStateFlow<DetectorState>(DetectorState.Ready)
        override val state: StateFlow<DetectorState> = _state.asStateFlow()
        override val labels: List<String> = List(80) { idx -> if (idx == 56) "chair" else "class_$idx" }

        @Volatile
        var currentThreads: Int = config.numThreads
        var onReconfigureThreadCount: ((Int) -> Boolean)? = null
        val detectCalls = AtomicInteger(0)
        var detectionsToReturn: List<Detection> = listOf(
            Detection(
                classId = 56,
                label = "chair",
                confidence = 0.87f,
                boundingBox = BoundingBox(0.375f, 0.3125f, 0.625f, 0.6875f),
                position = HorizontalPosition.CENTER,
                timestampMs = 1000L
            )
        )
        var rawOutputGenerator: (() -> FloatArray)? = null

        override fun initialize(): Boolean {
            _state.value = DetectorState.Ready
            return true
        }

        override fun activeThreadCount(): Int = currentThreads

        override fun reconfigureThreadCount(numThreads: Int): Boolean {
            val ok = onReconfigureThreadCount?.invoke(numThreads) ?: true
            if (!ok) return false
            currentThreads = numThreads
            _state.value = DetectorState.Ready
            return true
        }

        override fun estimatedScratchMemoryBytes(): Long = 4_915_200L

        override fun detect(bitmap: Bitmap, orientationDegrees: Int): List<Detection> =
            detectWithTimings(bitmap, orientationDegrees).detections

        override fun detectWithTimings(bitmap: Bitmap, orientationDegrees: Int): DetectorTimedResult {
            detectCalls.incrementAndGet()
            if (sleepPerDetectMs > 0L) Thread.sleep(sleepPerDetectMs)
            return DetectorTimedResult(
                detections = detectionsToReturn,
                rotationPreprocessNs = 1_000_000L,
                tensorPrepNs = 2_800_000L,
                interpreterNs = 250_000_000L,
                decodeNs = 1_500_000L,
                nmsNs = 200_000L,
                detectorTotalNs = 255_500_000L
            )
        }

        override fun detectForVerification(bitmap: Bitmap, orientationDegrees: Int): BackendInferenceOutcome {
            val timed = detectWithTimings(bitmap, orientationDegrees)
            val inputBytes = config.inputByteCount
            val inputSnap = ByteBuffer.allocateDirect(inputBytes).order(ByteOrder.nativeOrder())
            val fb = inputSnap.asFloatBuffer()
            for (i in 0 until config.inputElementCount) fb.put(i, 0.5f)
            inputSnap.position(0)
            inputSnap.limit(inputBytes)

            val raw = rawOutputGenerator?.invoke() ?: FloatArray(84 * 8400).apply {
                this[0] = 320f
                this[8400] = 320f
                this[2 * 8400] = 160f
                this[3 * 8400] = 240f
                this[(4 + 56) * 8400] = 0.87f
            }
            return BackendInferenceOutcome(
                backend = InferenceBackend.CPU,
                success = true,
                timedResult = timed,
                inputBufferSnapshot = inputSnap,
                outputShape = listOf(1, 84, 8400),
                rawOutputValues = raw,
                nonFiniteOutputCount = 0
            )
        }

        override fun runtimeMetadata(): DetectorRuntimeMetadata = DetectorRuntimeMetadata(
            modelPath = config.modelPath,
            modelAssetSizeBytes = 12_841_243L,
            modelInputLayout = TensorLayout.NCHW.name,
            modelInputShape = listOf(1, 3, 640, 640),
            modelOutputShape = listOf(1, 84, 8400),
            inputDataType = "FLOAT32",
            outputDataType = "FLOAT32",
            confidenceThreshold = config.confidenceThreshold,
            iouThreshold = config.iouThreshold,
            maxDetections = config.maxDetections,
            activeThreadCount = currentThreads,
            availableProcessors = 8,
            initializationDurationMs = 12.0,
            runtimeExecutionNote = "Fake CPU ($currentThreads threads)"
        )

        override fun close() {
            _state.value = DetectorState.Closed
        }
    }

    @Test
    fun unsupportedGpuRemainsInactiveAndReportsDeviceUnsupported() {
        val adapter = FakeGpuRuntimeAdapter(deviceSupported = false)
        val session = createTestGpuSession(adapter)

        val status = session.initializeSession()
        assertEquals(InferenceBackend.GPU, status.requestedBackend)
        assertEquals(InferenceBackend.CPU, status.activeBackend)
        assertEquals(BackendInitializationState.UNSUPPORTED, status.initState)
        assertEquals(GpuFailureCategory.DEVICE_UNSUPPORTED, status.failureCategory)
        assertFalse(session.isReady())
        // Delegate must not be created when CompatibilityList reports unsupported
        assertFalse(adapter.lifecycleEvents.contains("createDelegate"))
        session.shutdown()
    }

    @Test
    fun delegateInitializationFailureReportedAndCpuRemainsActive() {
        val adapter = FakeGpuRuntimeAdapter(deviceSupported = true, failDelegateCreate = true)
        val session = createTestGpuSession(adapter)

        val status = session.initializeSession()
        assertEquals(InferenceBackend.GPU, status.requestedBackend)
        assertEquals(InferenceBackend.CPU, status.activeBackend)
        assertEquals(BackendInitializationState.FAILED, status.initState)
        assertEquals(GpuFailureCategory.DELEGATE_INIT_FAILED, status.failureCategory)
        assertNotNull(status.failureReason)
        assertFalse(session.isReady())
        session.shutdown()
    }

    @Test
    fun interpreterInitFailureAndSchemaMismatchCloseInterpreterBeforeDelegate() {
        val adapterInitFail = FakeGpuRuntimeAdapter(failInterpreterCreate = true)
        val session1 = createTestGpuSession(adapterInitFail)
        val st1 = session1.initializeSession()
        assertEquals(BackendInitializationState.FAILED, st1.initState)
        assertEquals(GpuFailureCategory.DELEGATION_FAILED, st1.failureCategory)
        assertEquals(InferenceBackend.CPU, st1.activeBackend)
        assertTrue(adapterInitFail.lifecycleEvents.contains("delegate.close"))
        session1.shutdown()

        val adapterSchemaFail = FakeGpuRuntimeAdapter(schemaValid = false)
        val session2 = createTestGpuSession(adapterSchemaFail)
        val st2 = session2.initializeSession()
        assertEquals(BackendInitializationState.FAILED, st2.initState)
        assertEquals(GpuFailureCategory.MODEL_SCHEMA_INVALID, st2.failureCategory)
        assertEquals(InferenceBackend.CPU, st2.activeBackend)
        val closeOrder = adapterSchemaFail.lifecycleEvents.filter { it.endsWith(".close") }
        assertEquals(listOf("interpreter.close", "delegate.close"), closeOrder)
        session2.shutdown()
    }

    @Test
    fun sameThreadAffinityAndExactCloseOrderEnforcedAcrossLifecycle() {
        val adapter = FakeGpuRuntimeAdapter(deviceSupported = true)
        val session = createTestGpuSession(adapter)

        val ready = session.initializeSession()
        assertEquals(BackendInitializationState.READY, ready.initState)
        assertEquals(InferenceBackend.GPU, ready.activeBackend)
        assertTrue(session.isReady())

        val bmp = allocateTestBitmap()
        val out1 = session.detectWithTimings(bmp, 0)
        assertTrue(out1.success)
        assertEquals(1, out1.timedResult.detections.size)

        assertTrue(session.closeSession())
        assertEquals(BackendInitializationState.CLOSED, session.statusSnapshot().initState)
        assertEquals(InferenceBackend.CPU, session.statusSnapshot().activeBackend)

        // Every native call must have run on the exact same single owner thread
        assertEquals(1, adapter.threadIdsObserved.distinct().size)
        val closeEvents = adapter.lifecycleEvents.filter { it.endsWith(".close") }
        assertEquals(listOf("interpreter.close", "delegate.close"), closeEvents)
        session.shutdown()
    }

    @Test
    fun gpuInferenceFailureAndNonFiniteOutputAreNeverTreatedAsValidEmptyDetections() {
        val adapterErr = FakeGpuRuntimeAdapter(failOnRunNumber = 1)
        val sessionErr = createTestGpuSession(adapterErr)
        assertEquals(BackendInitializationState.READY, sessionErr.initializeSession().initState)
        val errOutcome = sessionErr.detectWithTimings(allocateTestBitmap(), 0)
        assertFalse(errOutcome.success)
        assertEquals(GpuFailureCategory.INFERENCE_FAILED, errOutcome.failureCategory)
        assertFalse(sessionErr.isReady())
        sessionErr.shutdown()

        val adapterNan = FakeGpuRuntimeAdapter(emitNonFiniteOnRun = true)
        val sessionNan = createTestGpuSession(adapterNan)
        assertEquals(BackendInitializationState.READY, sessionNan.initializeSession().initState)
        val nanOutcome = sessionNan.detectWithTimings(allocateTestBitmap(), 0)
        assertFalse(nanOutcome.success)
        assertEquals(GpuFailureCategory.NON_FINITE_OUTPUT, nanOutcome.failureCategory)
        assertEquals(1, nanOutcome.nonFiniteOutputCount)
        assertFalse(sessionNan.isReady())
        sessionNan.shutdown()
    }

    @Test
    fun failedExperimentalGpuInLiveAnalyzerPublishesErrorAndDoesNotEnterDecisionEngine() {
        val cpuDetector = FakeCpuObjectDetector()
        val analyzer = YoloFrameAnalyzer(
            detector = cpuDetector,
            elapsedTimeProvider = { 2_000L },
            wallTimeProvider = { 2_000L }
        )
        val adapter = FakeGpuRuntimeAdapter(failOnRunNumber = 1)
        val gpuSession = createTestGpuSession(adapter)
        assertEquals(BackendInitializationState.READY, gpuSession.initializeSession().initState)

        assertTrue(analyzer.beginExclusiveDetectorBenchmark())
        analyzer.setExperimentalBackendSession(gpuSession)
        analyzer.endExclusiveDetectorBenchmark()

        val bmp = allocateTestBitmap()
        val frame = object : CameraFrame {
            override val metadata = CameraFrameMetadata(
                source = CameraFrameSource.PHONE_CAMERA_X,
                sessionId = 1L,
                width = 640,
                height = 480,
                pixelFormat = CameraFramePixelFormat.CAMERAX_IMAGE_PROXY,
                rotationDegrees = 0,
                arrivalElapsedMs = 1_995L,
                ownership = FrameBufferOwnership.BORROWED_LIFECYCLE_MANAGED
            )
            override val isReleased: Boolean = false
            override fun toBitmap(): Bitmap = bmp
            override fun release() {}
        }

        val samples = mutableListOf<LiveInferenceSample>()
        analyzer.onBenchmarkSample = { samples += it }
        val timings = analyzer.analyzeFrameWithGeneration(frame, analyzer.currentGeneration())

        assertFalse(timings.published)
        assertNotNull(timings.errorMessage)
        assertEquals(1, samples.size)
        assertTrue(samples[0].failed)
        assertFalse(samples[0].published)
        assertEquals(DetectorStatusCode.INFERENCE_ERROR, analyzer.yoloState.value.statusCode)
        assertEquals(0, cpuDetector.detectCalls.get())

        // Clearing override preserves CPU behavior
        assertTrue(analyzer.beginExclusiveDetectorBenchmark())
        analyzer.setExperimentalBackendSession(null)
        analyzer.endExclusiveDetectorBenchmark()
        val cpuTimings = analyzer.analyzeFrameWithGeneration(frame, analyzer.currentGeneration())
        assertTrue(cpuTimings.published)
        assertEquals(1, cpuDetector.detectCalls.get())
        gpuSession.shutdown()
    }

    @Test
    fun controlledComparisonExcludesFailedSamplesRestoresCpuAndRejectsConcurrentRuns() {
        val cpuDetector = FakeCpuObjectDetector()
        val analyzer = YoloFrameAnalyzer(cpuDetector)
        // Fail GPU on measured iteration #3 (after 2 warmup + 2 measured = run #4)
        val adapter = FakeGpuRuntimeAdapter(failOnRunNumber = 5, sleepPerRunMs = 5L)
        lateinit var gpuSession: ExperimentalGpuDetectorSession

        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = cpuDetector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(FrameScheduler(5.0)),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor(),
            gpuSessionFactory = {
                gpuSession = createTestGpuSession(adapter)
                gpuSession
            }
        )

        assertTrue(coordinator.startControlledBackendComparison(warmupIterations = 2, measuredIterations = 5, repeatsPerBackend = 1))
        assertFalse("Concurrent benchmark start must be rejected", coordinator.startControlledBackendComparison(2, 5))

        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        assertEquals(InferenceBackend.CPU, state.backendStatus.activeBackend)
        assertEquals(4, cpuDetector.activeThreadCount())
        assertEquals(DetectorState.Ready, cpuDetector.state.value)

        val summary = state.controlledBackendComparison
        assertNotNull(summary)
        val gpuLeg = summary!!.legs.first { it.backend == InferenceBackend.GPU }
        assertEquals(2, gpuLeg.successfulIterations)
        assertEquals(1, gpuLeg.failedIterations)
        assertEquals(2, gpuLeg.stageLatencies.detectorTotal.sampleCount)
        assertEquals(GpuFailureCategory.INFERENCE_FAILED, gpuLeg.failureCategory)
        assertEquals(BackendInitializationState.CLOSED, gpuSession.statusSnapshot().initState)
        coordinator.shutdown()
    }

    @Test
    fun cancellationAndRestorationFailureAreHandledExplicitly() {
        val cpuDetector = FakeCpuObjectDetector()
        // Fail restoration back to 4 threads after a GPU run
        val adapter = FakeGpuRuntimeAdapter(sleepPerRunMs = 15L)
        cpuDetector.onReconfigureThreadCount = { false }
        val analyzer = YoloFrameAnalyzer(cpuDetector)
        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = cpuDetector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(FrameScheduler(5.0)),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor(),
            gpuSessionFactory = { createTestGpuSession(adapter) }
        )

        assertTrue(coordinator.startControlledBackendComparison(warmupIterations = 5, measuredIterations = 20, repeatsPerBackend = 1))
        Thread.sleep(40)
        coordinator.cancelBenchmark("User cancelled GPU test")

        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(BenchmarkLifecycleState.CANCELLED, coordinator.state.value.lifecycleState)
        assertEquals(InferenceBackend.CPU, coordinator.state.value.backendStatus.activeBackend)
        coordinator.shutdown()

        // Restoration failure reporting when scheduler/thread restoration fails
        val brokenCpu = FakeCpuObjectDetector(DetectorConfig(numThreads = 4)).apply {
            currentThreads = 2 // force mismatch so restoration path runs
            onReconfigureThreadCount = { false }
        }
        val coordinator2 = InferenceBenchmarkCoordinator(
            objectDetector = brokenCpu,
            yoloAnalyzer = YoloFrameAnalyzer(brokenCpu),
            frameDispatcher = FrameAnalysisDispatcher(FrameScheduler(5.0)),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { false },
            bitmapFactory = { allocateTestBitmap() },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor(),
            gpuSessionFactory = { createTestGpuSession(FakeGpuRuntimeAdapter()) }
        )
        assertTrue(coordinator2.checkGpuCompatibility())
        val d2 = System.currentTimeMillis() + 3_000L
        while (coordinator2.state.value.isRunning && System.currentTimeMillis() < d2) Thread.sleep(10)
        assertEquals(BenchmarkLifecycleState.COMPLETED, coordinator2.state.value.lifecycleState)

        // Now force restoration error via live benchmark when thread restoration fails
        assertTrue(coordinator2.startControlledBackendComparison(warmupIterations = 1, measuredIterations = 2, repeatsPerBackend = 1))
        val d3 = System.currentTimeMillis() + 3_000L
        while (coordinator2.state.value.isRunning && System.currentTimeMillis() < d3) Thread.sleep(10)
        assertEquals(BenchmarkLifecycleState.ERROR, coordinator2.state.value.lifecycleState)
        assertTrue(coordinator2.state.value.errorMessage!!.contains("restoration", ignoreCase = true))
        coordinator2.shutdown()
    }

    @Test
    fun sameFrameVerificationComparesInputRawOutputAndNonEmptyDetections() {
        val cpuDetector = FakeCpuObjectDetector()
        val adapter = FakeGpuRuntimeAdapter(deviceSupported = true)
        val analyzer = YoloFrameAnalyzer(cpuDetector)
        val capturedBmp = allocateTestBitmap()

        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = cpuDetector,
            yoloAnalyzer = analyzer,
            frameDispatcher = FrameAnalysisDispatcher(),
            thermalProvider = { testThermalSnapshot() },
            isLiveCameraReady = { true },
            singleFrameCapturer = { cb ->
                cb(
                    Result.success(
                        CapturedInMemoryFrame(
                            bitmap = capturedBmp,
                            rotationDegrees = 90,
                            width = 640,
                            height = 480,
                            capturedAtElapsedMs = 1000L
                        )
                    )
                )
            },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor(),
            gpuSessionFactory = { createTestGpuSession(adapter) }
        )

        assertTrue(coordinator.startSameFrameBackendVerification())
        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        val sf = state.sameFrameBackendVerification
        assertNotNull(sf)
        assertTrue(sf!!.inputTensorEquivalence!!.isBitwiseEqual)
        assertTrue(sf.rawOutputComparison!!.isValid)
        assertTrue(sf.rawOutputComparison!!.shapesMatch)
        assertEquals(0, sf.rawOutputComparison!!.gpuNonFiniteCount)
        assertTrue(sf.detectionConsistency!!.hasNonEmptyDetections)
        assertTrue(sf.detectionConsistency!!.meetsEquivalenceCriteria)
        assertEquals(1, sf.detectionConsistency!!.matchedPairs.size)
        assertTrue(sf.detectionConsistency!!.missingHighConfidenceCentralDetections.isEmpty())
        assertTrue(state.lastCompletedReportText!!.contains("[Same-Frame CPU vs GPU Correctness Verification]"))
        coordinator.shutdown()
    }

    @Test
    fun outputValidationAndClassAwareDetectionComparisonEnforceNonEmptyAndCentralCriteria() {
        // 1. Output shape and finite validation
        val validTensor = Array(1) { Array(84) { FloatArray(8400) { 0.1f } } }
        assertTrue(YoloOutputDecoder.validateOutputTensor(validTensor, 84, 8400).isValid)

        validTensor[0][5][123] = Float.POSITIVE_INFINITY
        val infRes = YoloOutputDecoder.validateOutputTensor(validTensor, 84, 8400)
        assertFalse(infRes.isValid)
        assertEquals(GpuFailureCategory.NON_FINITE_OUTPUT, infRes.failureCategory)
        assertEquals(1, infRes.nonFiniteCount)

        val badShape = Array(1) { Array(10) { FloatArray(8400) } }
        val shapeRes = YoloOutputDecoder.validateOutputTensor(badShape, 84, 8400)
        assertFalse(shapeRes.isValid)
        assertEquals(GpuFailureCategory.INVALID_OUTPUT_SHAPE, shapeRes.failureCategory)

        // 2. Zero detections must NOT be treated as meaningful equivalence
        val emptyComp = BackendComparisonHelper.compareBackendDetections(emptyList(), emptyList())
        assertFalse(emptyComp.hasNonEmptyDetections)
        assertFalse(emptyComp.meetsEquivalenceCriteria)
        assertTrue(emptyComp.evidenceNote.contains("ZERO_DETECTIONS"))

        // 3. Disappeared high-confidence central detection must be flagged
        val centralPerson = Detection(
            classId = 0,
            label = "person",
            confidence = 0.88f,
            boundingBox = BoundingBox(0.40f, 0.20f, 0.60f, 0.80f),
            position = HorizontalPosition.CENTER,
            timestampMs = 1L
        )
        val peripheralBottle = Detection(
            classId = 39,
            label = "bottle",
            confidence = 0.72f,
            boundingBox = BoundingBox(0.05f, 0.40f, 0.15f, 0.70f),
            position = HorizontalPosition.LEFT,
            timestampMs = 1L
        )
        val comp = BackendComparisonHelper.compareBackendDetections(
            reference = listOf(centralPerson, peripheralBottle),
            candidate = listOf(peripheralBottle)
        )
        assertTrue(comp.hasNonEmptyDetections)
        assertFalse(comp.meetsEquivalenceCriteria)
        assertEquals(1, comp.matchedPairs.size)
        assertEquals(1, comp.unmatchedReference.size)
        assertEquals(1, comp.missingHighConfidenceCentralDetections.size)
        assertEquals("person", comp.missingHighConfidenceCentralDetections[0].label)

        // 4. Matched detection exceeding confidence diff (>0.05) fails criteria
        val shiftedCentral = centralPerson.copy(confidence = 0.75f)
        val confFail = BackendComparisonHelper.compareBackendDetections(
            reference = listOf(centralPerson),
            candidate = listOf(shiftedCentral)
        )
        assertFalse(confFail.meetsEquivalenceCriteria)
        assertEquals(1, confFail.missingHighConfidenceCentralDetections.size)
    }

    @Test
    fun sustainedGpuStopsSafelyOnSevereThermalPressureAndRestoresCpu() {
        val cpuDetector = FakeCpuObjectDetector()
        val analyzer = YoloFrameAnalyzer(cpuDetector)
        val scheduler = FrameScheduler(targetFps = 5.0)
        val dispatcher = FrameAnalysisDispatcher(scheduler)
        val elapsedClock = AtomicLong(1_000L)
        val adapter = FakeGpuRuntimeAdapter()

        val coordinator = InferenceBenchmarkCoordinator(
            objectDetector = cpuDetector,
            yoloAnalyzer = analyzer,
            frameDispatcher = dispatcher,
            thermalProvider = {
                val t = elapsedClock.get()
                if (t >= 4_000L) {
                    testThermalSnapshot(t, thermalCode = 3, label = "SEVERE")
                } else {
                    testThermalSnapshot(t, thermalCode = 0, label = "NONE")
                }
            },
            isLiveCameraReady = { true },
            elapsedTimeProvider = { elapsedClock.get() },
            sleepFn = {
                val t = elapsedClock.addAndGet(1_000L)
                analyzer.onBenchmarkSample?.invoke(
                    LiveInferenceSample(
                        completedElapsedMs = t,
                        published = true,
                        failed = false,
                        stageTimings = InferenceStageTimings(
                            interpreterNs = 50_000_000L,
                            detectorTotalNs = 55_000_000L,
                            totalFrameProcessingNs = 58_000_000L
                        )
                    )
                )
            },
            availableProcessorsProvider = { 8 },
            benchmarkExecutor = Executors.newSingleThreadExecutor(),
            gpuSessionFactory = { createTestGpuSession(adapter) }
        )

        coordinator.setSchedulerMode(SchedulerBenchmarkMode.UNTHROTTLED)
        assertTrue(coordinator.startSustainedGpuBenchmark(warmupSeconds = 1, measuredSeconds = 300))

        val deadline = System.currentTimeMillis() + 5_000L
        while (coordinator.state.value.isRunning && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val state = coordinator.state.value
        assertEquals(BenchmarkLifecycleState.COMPLETED, state.lifecycleState)
        assertEquals(5.0, scheduler.targetFps, 0.001)
        assertEquals(InferenceBackend.CPU, state.backendStatus.activeBackend)
        assertNull(analyzer.activeExperimentalBackend())
        val sus = state.sustainedGpuSummary
        assertNotNull(sus)
        assertNotNull(sus!!.stoppedEarlyReason)
        assertTrue(sus.stoppedEarlyReason!!.contains("SEVERE", ignoreCase = true))
        coordinator.shutdown()
    }
}
